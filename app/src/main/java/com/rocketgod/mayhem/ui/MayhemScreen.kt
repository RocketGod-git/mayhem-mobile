package com.rocketgod.mayhem.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.AppVisibility
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.NavBar
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine

/** The diagnostics log window: opened from Settings › Log, closed from its own ✕. */
object LogUi { var open by mutableStateOf(false) }

/** The driver's last word and whether a radio is up, for Settings' radio card (the header that showed them is gone). */
object RadioStatus { var text by mutableStateOf(""); var connected by mutableStateOf(false) }

/**
 * Root: a short action bar on top (HOME · FAVES · MUTE · SETTINGS), the open app or Home, and your apps in a
 * full-width scroller along the bottom where the thumb is. The lit app is where you are. Back goes Home from an app,
 * back to the app from Settings, and out of Mayhem from Home.
 */
@Composable
fun MayhemScreen(status: String, connected: Boolean) {
    val accent = Palette.accent
    val d = rememberDims()
    val current by Apps.current.collectAsState()
    val crowOn = com.rocketgod.mayhem.core.crow.EvilCrow.link.collectAsState().value != null
    val flipperOn = com.rocketgod.mayhem.core.flipper.FlipperZero.link.collectAsState().value != null
    var faves by remember { mutableStateOf(false) }
    SideEffect { RadioStatus.text = status; RadioStatus.connected = connected }
    BackHandler(enabled = current != null) { Apps.back() }
    // FQ over the app (or Home) closes before anything under it
    val fqOpen by Apps.fqOpen.collectAsState()
    BackHandler(enabled = fqOpen) { Apps.closeFq() }
    // an RTL-SDR became the radio while TX or Troll was open (or under Settings): back to Home, where it can't be reopened
    LaunchedEffect(Unit) { Radio.kind.collect { k -> if (AppVisibility.hidden(Apps.playing(), k)) Apps.home() } }
    // registered after, so it wins: back closes the RADIO panel before it leaves the app under it
    BackHandler(enabled = RadioUi.open) { RadioUi.open = false }
    // and Chat, over everything, closes first of all
    BackHandler(enabled = ChatUi.open) { ChatUi.open = false }
    // every screen, Home included, is a live receiver: none of them may dim and lock mid-listen
    val view = LocalView.current
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
    val inPip by Pip.active.collectAsState()
    // The per-app output volume follows the open app: Audio, HD and Home each get their own, every other app drives
    // its own level in its processor, so it hands the engine a flat gain.
    LaunchedEffect(current) {
        com.rocketgod.mayhem.core.AppVolume.activate(when (current) {
            null -> "home"
            MayhemApp.AUDIO -> "audio"
            MayhemApp.HD -> "hd"
            else -> null
        })
    }
    FoldWatch()
    if (inPip) { PipView(Apps.playing(), accent); return }
    // A foldable's inner display held on its side: the top bar becomes a rail on the leading edge, as iPhone Duo puts
    // its bars on a side edge. The open app keeps its place whichever way the bar sits, so nothing in it rebuilds.
    // Half open like a book there is no rail: the page before the fold carries the top bar over the readout and the
    // waterfall, the page after it the app's own controls over the app strip, two halves with the same edges.
    val book = FoldState.hinged && d.fold == FoldPose.BOOK
    val rail = FoldState.hinged && d.cls != ScreenClass.COMPACT && d.widthDp > d.heightDp && !book
    // book pose: where the bar ends and the strip starts (window pixels) and how tall each is
    var barBottom by remember { mutableFloatStateOf(0f) }
    var barH by remember { mutableIntStateOf(0) }
    var stripTop by remember { mutableFloatStateOf(0f) }
    var stripH by remember { mutableIntStateOf(0) }
    // the bars keep the same margin from the fold as the halves do; the flat skins' bars have none of their own
    val barInset = if (!Palette.glass) Modifier.padding(horizontal = d.pad) else Modifier
    // the bars' margin from the fold, their own (glass) or the one given here (flat skins): the halves' margin
    val barMargin = if (Palette.glass) d.dp(8f) else d.pad
    // the gap under the strip, so the half before the fold ends where the strip's pill does
    val stripFoot = if (Palette.glass) d.dp(6f) else 0.dp
    Box(Modifier.fillMaxSize().background(if (Palette.glass) Glass.ground else Palette.paper)) {
        // Layered Glass: the ground with its two slow color fields, behind everything
        if (Palette.glass) GlassGround()
        Column(Modifier.fillMaxSize().statusBarsPadding().displayCutoutPadding().navigationBarsPadding()) {
            if (!rail && !book) TopBar(current, connected, accent, favesOpen = faves) { faves = true }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Row(Modifier.fillMaxSize()) {
                    if (rail) TopBar(current, connected, accent, favesOpen = faves, vertical = true) { faves = true }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        // book pose: the notice of no radio sits on the page after the fold, beside the bar; the Evil
                        // Crow app runs off its own USB serial, not the SDR, so it never shows the "no radio" notice
                        // nor does ProtoPirate while an Evil Crow is connected: it receives fobs through the Crow. The
                        // Flipper Zero app and a Flipper on the port work the same way.
                        if (!connected && current != MayhemApp.EVILCROW && current != MayhemApp.FLIPPER &&
                            !((crowOn || flipperOn) && current == MayhemApp.PROTOPIRATE))
                            RadioMissing(if (crowOn) CROW_ONLY else if (flipperOn) FLIPPER_ONLY else status, if (book) Modifier.foldSide(start = false, inner = if (Palette.glass) d.dp(8f) else 0.dp) else Modifier)
                        // a little air under the bar: the readout's top chevrons sat right against it
                        val padTop = d.dp(if (d.cls != ScreenClass.COMPACT) 6f else 10f)
                        // book pose: an app laid out in two halves (FoldPanes) takes the full height and keeps itself
                        // clear of the bar and the strip; one that is not (and Chat or the RADIO panel over it) is kept
                        // clear of both here. Read at layout, so the first frame already has it right.
                        val bookClear = Modifier.layout { m, cs ->
                            val fb = book && (BookPanes.count == 0 || ChatUi.open || RadioUi.open)
                            val t = if (fb) barH else 0
                            val b = if (fb && !ChatUi.open) (stripH - stripFoot.roundToPx()).coerceAtLeast(0) else 0
                            val p = m.measure(cs.offset(vertical = -(t + b)))
                            layout(p.width, p.height + t + b) { p.place(0, t) }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth().then(bookClear)
                            .padding(start = d.pad, end = d.pad, top = padTop, bottom = if (book) stripFoot else 0.dp)) {
                            CompositionLocalProvider(LocalBookChrome provides (if (book) BookChrome(barBottom, stripTop, padTop, d.pad) else null)) {
                                when (current) {
                                    null -> Launcher(accent)
                                    MayhemApp.HAM -> HamScreen(accent)
                                    MayhemApp.HAMPLUS -> HamPlusScreen(accent)
                                    MayhemApp.CB -> CbScreen(accent)
                                    MayhemApp.GMRS -> GmrsScreen(accent)
                                    MayhemApp.JS8 -> Js8Screen(accent)
                                    MayhemApp.AUDIO -> AudioScreen(accent)
                                    MayhemApp.HD -> HdScreen(accent)
                                    MayhemApp.DEVICES -> DevicesScreen(accent)
                                    MayhemApp.PROTOPIRATE -> ProtoPirateScreen(accent)
                                    MayhemApp.SAT -> SatScreen(accent)
                                    MayhemApp.SATCOM -> SatcomScreen(accent)
                                    MayhemApp.ADSB -> AdsbScreen(accent)
                                    MayhemApp.AIRBAND -> AirbandScreen(accent)
                                    MayhemApp.MILITARY -> MilitaryScreen(accent)
                                    MayhemApp.AIS -> AisScreen(accent)
                                    MayhemApp.APRS -> AprsScreen(accent)
                                    MayhemApp.PAGER -> PagerScreen(accent)
                                    MayhemApp.ERT -> MetersScreen(accent)
                                    MayhemApp.LORA -> LoraScreen(accent)
                                    MayhemApp.BTLE -> BtleScreen(accent)
                                    MayhemApp.WLAN -> WlanScreen(accent)
                                    MayhemApp.VDL2 -> AcarsScreen(accent, vdl = true)
                                    MayhemApp.HFDL -> AcarsScreen(accent, hf = true)
                                    MayhemApp.ACARS -> AcarsScreen(accent)
                                    MayhemApp.TRAINS -> TrainsScreen(accent)
                                    MayhemApp.FLEET -> FleetScreen(accent)
                                    MayhemApp.CELL -> CellScreen(accent)
                                    MayhemApp.ATSC -> AtscScreen(accent)
                                    MayhemApp.SONDES -> SondesScreen(accent)
                                    MayhemApp.UAT -> UatScreen(accent)
                                    MayhemApp.PROWL -> ProwlScreen(accent)
                                    MayhemApp.LOOKING_GLASS -> LookingGlassScreen(accent)
                                    MayhemApp.SEARCH -> SearchScreen(accent)
                                    MayhemApp.ANALYZER -> AnalyzerScreen(accent)
                                    MayhemApp.LIVE_EYE -> LiveEyeScreen(accent)
                                    MayhemApp.DUPLEX -> DuplexScreen(accent)
                                    MayhemApp.DOPPLER -> RadarScreen(accent)
                                    MayhemApp.SPECTRUM -> SpectrumScreen(accent)
                                    MayhemApp.CAPTURE -> CaptureScreen(accent)
                                    MayhemApp.EVILCROW -> EvilCrowScreen(accent)
                                    MayhemApp.FLIPPER -> FlipperScreen(accent)
                                    MayhemApp.TRANSMIT -> TxScreen(accent)
                                    MayhemApp.SIGGEN -> SigGenScreen(accent)
                                    MayhemApp.TROLL -> TrollScreen(accent)
                                    MayhemApp.SETTINGS -> SettingsScreen(accent)
                                    // FQ never becomes the current app: it opens over it (below)
                                    MayhemApp.FQ -> {}
                                }
                                // FQ, the frequency directory, over the app, which keeps running and receiving underneath
                                if (fqOpen) FqScreen()
                                // over the app, which keeps running and receiving underneath
                                if (RadioUi.open) RadioPanel()
                                // Chat over the app too, which keeps running underneath
                                if (ChatUi.open) ChatScreen()
                            }
                        }
                    }
                }
                if (book) {
                    // the top bar over the page before the fold, the app strip under the page after it
                    TopBar(current, connected, accent, favesOpen = faves, modifier = Modifier.align(Alignment.TopStart).foldSide(start = true, inner = barMargin)
                        .onGloballyPositioned { barBottom = it.positionInWindow().y + it.size.height; barH = it.size.height }.then(barInset)) { faves = true }
                    if (!ChatUi.open) AppScroller(current, Modifier.align(Alignment.BottomStart).foldSide(start = false, inner = barMargin)
                        .onGloballyPositioned { stripTop = it.positionInWindow().y; stripH = it.size.height }.then(barInset))
                }
            }
            if (!book && !ChatUi.open) AppScroller(current)
        }
        // book pose: on the page after the fold, never across it
        NoticeBar(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = d.dp(if (Palette.glass) 80f else 68f)).then(if (book) Modifier.foldSide(start = false) else Modifier))
        if (faves) FavesSheet(accent) { faves = false }
        if (LogUi.open) LogWindow(onClose = { LogUi.open = false })
        UpdateDialog()
        PlutoWideDialog()
    }
}

/** What an app is called in the bar: short enough that four or five fit across a phone. Only the longest names
 *  get a bar name of their own; Settings, FAVES and each app's header say the full one. */
internal fun barLabel(app: MayhemApp): String = when (app) {
    MayhemApp.LOOKING_GLASS -> "GLASS"
    MayhemApp.SAT -> "SATS"
    MayhemApp.TRANSMIT -> "TX"
    MayhemApp.UAT -> "FLIGHT UAT"
    MayhemApp.ERT -> "METERS"
    MayhemApp.ACARS, MayhemApp.VDL2, MayhemApp.HFDL -> "FLIGHT MSGS"
    MayhemApp.ADSB -> "FLIGHTS"
    MayhemApp.SONDES -> "BALLOONS"
    else -> app.title.uppercase()
}

/** The notice while an Evil Crow is the only radio: it runs ProtoPirate and the Evil Crow app, not the SDR apps. */
private const val CROW_ONLY = "Evil Crow connected, used by ProtoPirate and the Evil Crow app. The other apps need an SDR: plug in a HackRF, an RTL-SDR or a PlutoSDR via USB-OTG, or connect one on your network in RADIO"

/** The same notice while a Flipper Zero is the only radio. */
private const val FLIPPER_ONLY = "Flipper Zero connected, used by ProtoPirate and the Flipper Zero app. The other apps need an SDR, so plug in a HackRF, an RTL-SDR or a PlutoSDR via USB-OTG, or connect one on your network in RADIO"

/** No radio: one quiet line above the bar, in place of the status the header used to carry. */
@Composable
private fun RadioMissing(status: String, modifier: Modifier = Modifier) {
    val d = rememberDims()
    val glass = Palette.glass
    val shape = RoundedCornerShape(16.dp)
    // Layered Glass: a slim pane under the top bar, washed red from the left, the lamp glowing
    Row((if (glass) modifier.fillMaxWidth().padding(start = d.dp(8f), end = d.dp(8f), top = d.dp(8f))
            .glassPane(shape, Glass.paneDeep, elevation = 10.dp)
            .background(Brush.horizontalGradient(listOf(Palette.danger.copy(alpha = 0.14f), Color.Transparent)))
            .border(1.dp, Palette.danger.copy(alpha = 0.30f), shape).padding(horizontal = d.dp(14f), vertical = d.dp(9f))
        else modifier.fillMaxWidth().background(Palette.danger.copy(alpha = 0.12f)).padding(horizontal = d.pad, vertical = d.dp(6f))),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).then(if (glass) Modifier.shadow(6.dp, CircleShape, ambientColor = Palette.danger, spotColor = Palette.danger) else Modifier).background(Palette.danger, CircleShape))
        Spacer(Modifier.width(d.dp(8f)))
        // a phone wraps the whole line rather than cutting it off
        Text(status.ifBlank { "No radio · plug in a HackRF, an RTL-SDR or a PlutoSDR over USB-OTG" }, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
    }
}

/** HOME · FAVES · MUTE · CHAT · SETTINGS, icon and word on one line: everything here works from any screen. RADIO opens
 *  from Settings and from the gain pill on every app's card. */
@Composable
private fun TopBar(current: MayhemApp?, connected: Boolean, accent: Color, favesOpen: Boolean, modifier: Modifier = Modifier,
                   vertical: Boolean = false, onFaves: () -> Unit) {
    val d = rememberDims()
    val muted by SdrEngine.muted.collectAsState()
    val onSettings = current == MayhemApp.SETTINGS
    val radioOpen = RadioUi.open
    val chatOpen = ChatUi.open
    val unread by com.rocketgod.mayhem.core.chat.Chat.unread.collectAsState()
    // a longer word gets a wider button, so SETTINGS fits beside four short ones on a phone
    fun w(label: String) = maxOf(1f, label.length / 5f)
    // tablets: a slimmer bar than the phone's, so the screen below starts higher
    val slim = d.cls != ScreenClass.COMPACT
    val glass = Palette.glass
    if (vertical) { TopRail(current, connected, accent, favesOpen, muted, unread, onFaves); return }
    // Layered Glass: a floating pane with rounded ends; the flat skins: an accent rule over a surface bar
    Column(if (glass) modifier.fillMaxWidth().padding(start = d.dp(8f), end = d.dp(8f), top = d.dp(6f)).glassPane(RoundedCornerShape(Glass.rPane))
           else modifier.fillMaxWidth().background(Palette.surface)) {
        if (!glass) Box(Modifier.fillMaxWidth().height(2.dp).background(accent))
        Row(Modifier.fillMaxWidth().height(d.dp(if (slim) 32f else if (glass) 52f else 44f)).padding(horizontal = d.dp(if (glass) 4f else 8f)), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
            TopButton(AppsIcon, "HOME", on = current == null && !radioOpen && !chatOpen, accent = accent, modifier = Modifier.weight(w("HOME"))) {
                RadioUi.open = false; ChatUi.open = false; Apps.closeFq(); if (current != null) Apps.home()
            }
            TopButton(StarIcon, "FAVES", on = favesOpen, accent = accent, modifier = Modifier.weight(w("FAVES"))) { onFaves() }
            TopButton(if (muted) SpeakerOffIcon else SpeakerIcon, if (muted) "MUTED" else "MUTE", on = false, accent = accent,
                warn = muted, modifier = Modifier.weight(w("MUTED"))) { SdrEngine.toggleMute() }
            // CHAT, with a small red dot while a message newer than my last read is waiting
            Box(Modifier.weight(w("CHAT"))) {
                TopButton(ChatIcon, "CHAT", on = chatOpen, accent = accent, modifier = Modifier.fillMaxWidth()) {
                    if (chatOpen) ChatUi.open = false else { RadioUi.open = false; ChatUi.open = true }
                }
                if (unread && !chatOpen) Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 6.dp).size(7.dp).background(Palette.danger, CircleShape))
            }
            Box(Modifier.weight(w("SETTINGS"))) {
                TopButton(GearIcon, "SETTINGS", on = onSettings && !radioOpen && !chatOpen, accent = accent, modifier = Modifier.fillMaxWidth()) {
                    RadioUi.open = false; ChatUi.open = false
                    if (onSettings) Apps.back() else Apps.open(MayhemApp.SETTINGS)
                }
                Box(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp).size(6.dp).background(if (connected) Palette.ok else Palette.danger, CircleShape))
            }
        }
        if (!glass) Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
    }
}

/** The top bar as a rail down the leading edge (a foldable's inner display on its side): the same five keys, each its
 *  icon over its name, from the top; half open on a table they move under the fold, in reach, and never sit on it. */
@Composable
private fun TopRail(current: MayhemApp?, connected: Boolean, accent: Color, favesOpen: Boolean, muted: Boolean, unread: Boolean, onFaves: () -> Unit) {
    val d = rememberDims()
    val onSettings = current == MayhemApp.SETTINGS
    val radioOpen = RadioUi.open
    val chatOpen = ChatUi.open
    val glass = Palette.glass
    val probe = rememberFoldProbe()
    val c = probe.crease()
    val density = LocalDensity.current
    val top by animateDpAsState(if (c != null && !c.vertical) with(density) { c.rect.bottom.toDp() } else 0.dp, tween(350), label = "railTop")
    Column((if (glass) Modifier.fillMaxHeight().width(d.dp(76f)).padding(d.dp(4f)).glassPane(RoundedCornerShape(Glass.rPane))
            else Modifier.fillMaxHeight().width(d.dp(76f)).background(Palette.surface)).then(probe.modifier)
        .padding(top = top).padding(horizontal = d.dp(6f), vertical = d.dp(8f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        // each key takes its full height when the rail has room for it, and shrinks to fit when it does not (under the
        // fold on a table the rail has about half the height), so all five stay on screen
        val key = Modifier.fillMaxWidth().weight(1f, fill = false)
        TopButton(AppsIcon, "HOME", on = current == null && !radioOpen && !chatOpen, accent = accent, modifier = key, stacked = true) {
            RadioUi.open = false; ChatUi.open = false; Apps.closeFq(); if (current != null) Apps.home()
        }
        TopButton(StarIcon, "FAVES", on = favesOpen, accent = accent, modifier = key, stacked = true) { onFaves() }
        TopButton(if (muted) SpeakerOffIcon else SpeakerIcon, if (muted) "MUTED" else "MUTE", on = false, accent = accent,
            warn = muted, modifier = key, stacked = true) { SdrEngine.toggleMute() }
        Box(key) {
            TopButton(ChatIcon, "CHAT", on = chatOpen, accent = accent, modifier = Modifier.fillMaxWidth(), stacked = true) {
                if (chatOpen) ChatUi.open = false else { RadioUi.open = false; ChatUi.open = true }
            }
            if (unread && !chatOpen) Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 6.dp).size(7.dp).background(Palette.danger, CircleShape))
        }
        Box(key) {
            TopButton(GearIcon, "SETTINGS", on = onSettings && !radioOpen && !chatOpen, accent = accent, modifier = Modifier.fillMaxWidth(), stacked = true) {
                RadioUi.open = false; ChatUi.open = false
                if (onSettings) Apps.back() else Apps.open(MayhemApp.SETTINGS)
            }
            Box(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp).size(6.dp).background(if (connected) Palette.ok else Palette.danger, CircleShape))
        }
    }
}

@Composable
private fun TopButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, accent: Color, modifier: Modifier,
                      warn: Boolean = false, labelTint: Color? = null, stacked: Boolean = false, iconOnly: Boolean = false, onClick: () -> Unit) {
    val d = rememberDims()
    val haptic = LocalHapticFeedback.current
    val glass = Palette.glass
    val c = if (warn) Palette.danger else if (on) accent else if (glass) Glass.mutedHi else Palette.ink
    val shape = RoundedCornerShape(if (glass) 14.dp else 8.dp)
    // Layered Glass: the open one is a soft accent capsule with a hairline and a glow, every one presses
    val look = if (glass) (if (on) Modifier.shadow(6.dp, shape, ambientColor = accent, spotColor = accent).clip(shape).background(accent.copy(alpha = 0.16f), shape)
            .border(1.dp, accent.copy(alpha = 0.34f), shape) else Modifier.clip(shape))
        else Modifier.clip(shape).background(if (on) Palette.panel else Color.Transparent)
    val labelColor = if (warn) Palette.danger else if (on) labelTint ?: (if (glass) Glass.inkHi else Palette.ink) else if (glass) Glass.mutedHi else Palette.muted
    if (stacked) {
        // in the side rail: the icon over the name
        Column(
            // a minimum: a name that needs two lines makes the key taller rather than being cut
            modifier.heightIn(min = d.dp(54f))
                .pressable(scale = 0.96f, look = look) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() },
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(icon, contentDescription = null, tint = c, modifier = Modifier.size(d.dp(20f)))
            Spacer(Modifier.height(d.dp(4f)))
            Text(label, color = labelColor, fontFamily = Mono, fontWeight = FontWeight.Bold,
                fontSize = d.sp(9f), letterSpacing = 0.5.sp)
        }
        return
    }
    Row(
        modifier.heightIn(min = d.dp(if (d.cls != ScreenClass.COMPACT) 27f else if (glass) 44f else 34f))
            .pressable(scale = 0.96f, look = look) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() },
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = if (iconOnly) label else null, tint = c, modifier = Modifier.size(d.dp(18f)))
        if (!iconOnly) Spacer(Modifier.width(d.dp(if (glass) 4f else 6f)))
        // a name that does not fit its key (the half page of a book fold) steps its size down a little; past that it
        // wraps and the key grows, never cut
        var fit by remember(label) { mutableFloatStateOf(1f) }
        val shrinking = fit > 0.75f
        if (!iconOnly) Text(label, color = if (warn) Palette.danger else if (on) labelTint ?: (if (glass) Glass.inkHi else Palette.ink) else if (glass) Glass.mutedHi else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold,
            fontSize = d.sp(10f) * fit, letterSpacing = 1.sp * fit, softWrap = !shrinking,
            onTextLayout = { r -> if (shrinking && r.didOverflowWidth) fit *= 0.9f })
    }
}

/**
 * The apps ticked in Settings › Bar, in their order, along the bottom, drawn as a tool strip: a ⚙ square at the left
 * (which apps the bar shows, Settings › Bar), then one short uppercase key per app in a hairline pill. Each key is
 * faintly lit in its own tint; the open app (or the one Settings is open over) wears a glowing fill that slides
 * between keys. When the keys outgrow the row they scroll sideways with the open one kept centered and the edges glow
 * (as every scroller here does); when they fit they stretch to fill the pill. On Home nothing is lit.
 */
@Composable
private fun AppScroller(current: MayhemApp?, modifier: Modifier = Modifier) {
    val d = rememberDims()
    val saved by NavBar.bar.collectAsState()
    val kind by Radio.kind.collectAsState()
    // the ticked apps less the ones this radio hides (TX and Troll on an RTL-SDR)
    val bar = AppVisibility.visible(saved, kind)
    var asking by remember { mutableStateOf<MayhemApp?>(null) }
    asking?.let { app -> NeedsHackRfDialog(app) { asking = null } }
    val onSettings = current == MayhemApp.SETTINGS
    // the bar key lit: FQ while it is open over the app, else the app
    val fqOpen by Apps.fqOpen.collectAsState()
    val lit = if (fqOpen) MayhemApp.FQ else (if (onSettings) Apps.settingsOver() else current)?.barKey()
    // Layered Glass: the bar floats as a pane with rounded ends; the flat skins keep the plain strip
    Row((if (Palette.glass) modifier.fillMaxWidth().padding(start = d.dp(8f), end = d.dp(8f), top = d.dp(6f), bottom = d.dp(6f))
            .glassPane(RoundedCornerShape(22.dp)).height(StripGeo.band + 4.dp).padding(horizontal = d.dp(6f))
        else modifier.fillMaxWidth().background(Palette.paper).height(StripGeo.band).padding(horizontal = d.pad)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StripGear { SettingsNav.open("bar") }
        StripSegments(bar, lit, Modifier.weight(1f)) { app ->
            RadioUi.open = false
            when {
                // FQ opens over the running app; any other key closes it and goes to that app (or back to the one underneath)
                app == MayhemApp.FQ -> Apps.openFq()
                current?.barKey() == app -> Apps.closeFq()
                // the app Settings is open over: just close Settings, don't start it again
                onSettings && Apps.settingsOver()?.barKey() == app -> Apps.back()
                Radio.blockedBecause(app).isNotEmpty() -> asking = app
                else -> Apps.openPicked(app)
            }
        }
    }
}

/** The strip's measurements: the touch band, the visible pill and ⚙ square inside it, and the keys. */
private object StripGeo {
    val band = 54.dp
    val pill = 44.dp
    val inset = 0.dp
    val gap = 6.dp
    val segMin = 56.dp
    val segPad = 16.dp
    val corner = 8.dp
}

/**
 * The bar's scroll hint: on the side with more apps, the keys fade into the bar's own color under a soft accent glow
 * with a chevron drifting outward. It shows until you first drag the bar; while you scroll it stays dark, and when
 * you reach an end it comes back on the other side, pointing the way you came.
 */
private fun Modifier.barHint(scroll: androidx.compose.foundation.ScrollState): Modifier = composed {
    var touched by remember { mutableStateOf(false) }
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect { if (it is androidx.compose.foundation.interaction.DragInteraction.Start) touched = true }
    }
    val back = scroll.canScrollBackward; val fwd = scroll.canScrollForward; val moving = scroll.isScrollInProgress
    val wantStart = if (!touched) back else !moving && back && !fwd
    val wantEnd = if (!touched) fwd else !moving && fwd && !back
    val aStart by androidx.compose.animation.core.animateFloatAsState(if (wantStart) 1f else 0f, tween(350), label = "hintL")
    val aEnd by androidx.compose.animation.core.animateFloatAsState(if (wantEnd) 1f else 0f, tween(350), label = "hintR")
    // the drift runs only while a hint shows: an endless transition asks for a frame on every refresh, seen or not
    val still = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val drift by (if (wantStart || wantEnd || aStart > 0.01f || aEnd > 0.01f) androidx.compose.animation.core.rememberInfiniteTransition(label = "hint").animateFloat(0f, 1f,
        androidx.compose.animation.core.infiniteRepeatable(tween(800, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            androidx.compose.animation.core.RepeatMode.Reverse), label = "drift") else still)
    drawWithContent {
        drawContent()
        val paper = Palette.paper; val a = Palette.accent
        val depth = 46.dp.toPx()
        fun side(start: Boolean, k: Float) {
            if (k <= 0.01f) return
            val x0 = if (start) 0f else size.width - depth
            val outer = if (start) 0f else size.width; val inner = if (start) depth else size.width - depth
            drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(0f to paper.copy(alpha = k), 0.18f to paper.copy(alpha = k),
                0.55f to paper.copy(alpha = 0.7f * k), 1f to Color.Transparent, startX = outer, endX = inner), Offset(x0, 0f), Size(depth, size.height))
            drawRect(androidx.compose.ui.graphics.Brush.radialGradient(listOf(a.copy(alpha = 0.30f * k), Color.Transparent),
                center = Offset(outer, size.height / 2), radius = size.height * 0.7f), Offset(x0, 0f), Size(depth, size.height))
            // the chevron, drifting a few pixels outward and back
            val pad = (6f - 5f * drift).dp.toPx(); val w = 5.dp.toPx(); val h = 8.dp.toPx(); val cy = size.height / 2
            val tip = if (start) pad else size.width - pad
            val tail = if (start) tip + w else tip - w
            val stroke = 2.5f.dp.toPx()
            for ((al, sw) in listOf(0.25f to stroke * 3, 1f to stroke)) {
                drawLine(a.copy(alpha = al * k), Offset(tail, cy - h), Offset(tip, cy), sw, androidx.compose.ui.graphics.StrokeCap.Round)
                drawLine(a.copy(alpha = al * k), Offset(tip, cy), Offset(tail, cy + h), sw, androidx.compose.ui.graphics.StrokeCap.Round)
            }
        }
        side(true, aStart); side(false, aEnd)
    }
}

/** Shrinks a little while held, as a key does. */
@Composable
private fun pressScale(source: MutableInteractionSource, to: Float): Float {
    val pressed by source.collectIsPressedAsState()
    return animateFloatAsState(if (pressed) to else 1f, tween(120), label = "press").value
}

@Composable
private fun StripGear(onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val src = remember { MutableInteractionSource() }
    val k = pressScale(src, 0.92f)
    val shape = RoundedCornerShape(if (Palette.glass) 14.dp else StripGeo.corner)
    Box(Modifier.size(StripGeo.pill, StripGeo.band).semantics { contentDescription = "Choose apps"; role = Role.Button }
        .clickable(src, indication = null) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() },
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(StripGeo.pill).graphicsLayer { scaleX = k; scaleY = k }
            .then(if (Palette.glass) Modifier.glassCtl(shape) else Modifier.clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape)), contentAlignment = Alignment.Center) {
            Icon(GearIcon, contentDescription = null, tint = Palette.accent, modifier = Modifier.size(24.dp))
        }
    }
}

/** Where each key sits along the row (px), written as the row is measured and read by the fill and the scroll. */
private class KeySpots { var x = IntArray(0); var w = IntArray(0) }

@Composable
private fun StripSegments(apps: List<MayhemApp>, selected: MayhemApp?, modifier: Modifier, onPick: (MayhemApp) -> Unit) {
    val pill = RoundedCornerShape(if (Palette.glass) 14.dp else StripGeo.corner)
    // the keys fill the bar at the gear's full height, with no container drawn around them
    BoxWithConstraints(modifier.height(StripGeo.pill).clip(pill)) {
        val density = LocalDensity.current
        val viewport = constraints.maxWidth
        val scroll = rememberScrollState()
        val spots = remember { KeySpots() }
        var rowW by remember { mutableIntStateOf(0) }
        val idx = apps.indexOf(selected)
        val fillX = remember { Animatable(0f) }
        val fillW = remember { Animatable(0f) }
        var fillOn by remember { mutableStateOf(false) }
        val tint by animateColorAsState(if (selected != null) tintFor(selected) else Palette.accent, tween(240), label = "fill")
        // half open like a book the strip has room for only a few keys: the open one goes first (after the arrow), so it
        // and the keys after it show whole, names and all, rather than one key centered between two cut to glyphs
        val book = FoldState.hinged && rememberDims().fold == FoldPose.BOOK
        // the fill springs to the open key and the row scrolls it to the middle; from Home it appears in place
        LaunchedEffect(idx, apps, rowW, viewport, book) {
            if (idx < 0 || idx >= spots.x.size) { fillOn = false; return@LaunchedEffect }
            val x = spots.x[idx].toFloat(); val w = spots.w[idx].toFloat()
            val lead = if (idx > 0) with(density) { 40.dp.toPx() } else 0f
            val target = (if (book) x - lead else x + w / 2 - viewport / 2f).roundToInt().coerceIn(0, max(0, rowW - viewport))
            launch { scroll.animateScrollTo(target, tween(320)) }
            if (!fillOn) { fillX.snapTo(x); fillW.snapTo(w); fillOn = true }
            else {
                val sp = spring<Float>(dampingRatio = 0.82f, stiffness = 300f)
                launch { fillW.animateTo(w, sp) }
                fillX.animateTo(x, sp)
            }
        }
        Box(Modifier.fillMaxSize().barHint(scroll).horizontalScroll(scroll)) {
            val inset = with(density) { StripGeo.inset.roundToPx() }
            val gap = with(density) { StripGeo.gap.roundToPx() }
            val segMin = with(density) { StripGeo.segMin.roundToPx() }
            Layout(
                content = {
                    for (app in apps) StripSeg(app, barLabel(app), active = app == selected, tint = tintFor(app),
                        dim = Radio.blockedBecause(app).isNotEmpty()) { onPick(app) }
                },
                modifier = Modifier.fillMaxHeight().onSizeChanged { rowW = it.width }.drawBehind {
                    if (!fillOn || selected == null) return@drawBehind
                    // the open key: filled with its tint, glowing softly
                    val r = (if (Palette.glass) 14.dp else StripGeo.corner - StripGeo.inset).toPx()
                    val top = inset.toFloat(); val hh = size.height - 2 * inset
                    for (k in 3 downTo 1) {
                        val g = k * 2.dp.toPx()
                        drawRoundRect(tint.copy(alpha = 0.12f), Offset(fillX.value - g, top - g), Size(fillW.value + 2 * g, hh + 2 * g), CornerRadius(r + g))
                    }
                    if (Palette.glass) {
                        // the lit capsule: the color lightened at the top, a white top highlight
                        drawRoundRect(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(tint.lifted(0.34f), tint), startY = top, endY = top + hh),
                            Offset(fillX.value, top), Size(fillW.value, hh), CornerRadius(r))
                        drawRoundRect(Color.White.copy(alpha = 0.5f), Offset(fillX.value + r * 0.6f, top + 0.5.dp.toPx()), Size((fillW.value - r * 1.2f).coerceAtLeast(0f), 1.dp.toPx()), CornerRadius(1f))
                    } else drawRoundRect(tint, Offset(fillX.value, top), Size(fillW.value, hh), CornerRadius(r))
                },
            ) { ms, c ->
                val h = max(0, c.maxHeight - 2 * inset)
                val natural = IntArray(ms.size) { max(segMin, ms[it].maxIntrinsicWidth(h)) }
                // keys that fit stretch to fill the pill: an equal share each, any wider key keeping its own width
                val room = viewport - 2 * inset - gap * max(0, ms.size - 1)
                val widths = natural.copyOf()
                if (ms.isNotEmpty() && natural.sum() < room) {
                    val wide = BooleanArray(ms.size)
                    while (true) {
                        val free = ms.indices.filter { !wide[it] }
                        if (free.isEmpty()) break
                        val share = (room - ms.indices.filter { wide[it] }.sumOf { natural[it] }) / free.size
                        val over = free.filter { natural[it] > share }
                        if (over.isEmpty()) { free.forEach { widths[it] = share }; break }
                        over.forEach { wide[it] = true }
                    }
                }
                val ps = ms.mapIndexed { i, m -> m.measure(Constraints.fixed(widths[i], h)) }
                val xs = IntArray(ps.size); var x = inset
                for (i in ps.indices) { xs[i] = x; x += widths[i] + if (i < ps.size - 1) gap else 0 }
                spots.x = xs; spots.w = widths
                layout(max(x + inset, viewport), c.maxHeight) { ps.forEachIndexed { i, p -> p.place(xs[i], inset) } }
            }
        }
    }
}

/** One key: a single-line uppercase label on a faintly lit key of its own tint, ink-on-tint while open. */
@Composable
private fun StripSeg(app: MayhemApp, label: String, active: Boolean, tint: Color, dim: Boolean, onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val src = remember { MutableInteractionSource() }
    val k = pressScale(src, 0.94f)
    val glass = Palette.glass
    val key = RoundedCornerShape(if (glass) 14.dp else StripGeo.corner - StripGeo.inset)
    Box(Modifier.graphicsLayer { scaleX = k; scaleY = k; alpha = if (dim && !active) 0.45f else 1f }
        .semantics { role = Role.Button; selected = active }
        // every key: a breath of its tint and a hairline, so the strip reads as controls, not a list (Layered Glass: a
        // control fill washed in the family color; the open key is drawn clear so the lit fill shows through)
        .clip(key).then(
            if (!glass) Modifier.background(tint.copy(alpha = 0.07f)).border(1.dp, tint.copy(alpha = 0.22f), key)
            else if (active) Modifier
            else Modifier.background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(lerpC(Glass.ctl, tint, 0.12f), lerpC(Glass.ctl, tint, 0.05f))))
                .border(1.dp, lerpC(Glass.ctlLine, tint, 0.30f), key))
        .clickable(src, indication = null) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() }
        .padding(horizontal = StripGeo.segPad), contentAlignment = Alignment.Center) {
        // the app's own glyph (the Home tile's) beside its name, so the strip reads at a glance
        Row(verticalAlignment = Alignment.CenterVertically) {
            val onInk = if (glass) Glass.litInk else inkOn(tint)
            AppGlyph(app, if (active) onInk else tint, Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
            Text(label, color = if (active) onInk else Palette.ink.copy(alpha = if (glass) 0.92f else 0.82f), fontFamily = Mono, fontWeight = FontWeight.Bold,
                fontSize = if (glass) 13.sp else 14.sp, letterSpacing = 1.sp)
        }
    }
}

/** FAVES: the frequencies starred with ☆ beside the digits. A tap brings one back in its own app, as it was heard. */
@Composable
private fun FavesSheet(accent: Color, onClose: () -> Unit) {
    val d = rememberDims()
    val all by com.rocketgod.mayhem.core.Bookmarks.list.collectAsState()
    val kind by Radio.kind.collectAsState()
    // a favorite saved in an app this radio hides (TX or Troll on an RTL-SDR) stays saved but is not listed
    val list = all.filter { b -> !AppVisibility.hidden(b.app?.let { MayhemApp.byName(it) }, kind) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().heightIn(max = (d.heightDp * 0.75f).dp)
            .then(if (Palette.glass) Modifier.glassPane(RoundedCornerShape(24.dp), Glass.paneDeep, 24.dp)
                else Modifier.clip(RoundedCornerShape(14.dp)).background(Palette.surface).border(1.dp, Palette.line, RoundedCornerShape(14.dp)))
            .padding(d.dp(14f))) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(StarIcon, contentDescription = null, tint = accent, modifier = Modifier.size(d.dp(18f)))
                Spacer(Modifier.width(d.dp(8f)))
                if (Palette.glass) Text("Faves", color = Glass.inkHi, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = d.sp(20f), modifier = Modifier.weight(1f))
                else Text("FAVES", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), letterSpacing = 3.sp, modifier = Modifier.weight(1f))
                ToggleBox("DONE", false, accent) { onClose() }
            }
            Spacer(Modifier.height(d.dp(10f)))
            if (list.isEmpty()) Text("Nothing saved yet. Tap ☆ beside the frequency in any app to keep it here.",
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), lineHeight = d.sp(16f))
            else Column(Modifier.verticalScroll(rememberScrollState()).clip(RoundedCornerShape(10.dp)).border(1.dp, Palette.line, RoundedCornerShape(10.dp))) {
                list.forEachIndexed { i, b ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
                    val app = b.app?.let { n -> MayhemApp.byName(n) }
                    Row(Modifier.fillMaxWidth().clickable { onClose(); com.rocketgod.mayhem.core.Bookmarks.open(b) }.heightIn(min = d.dp(52f))
                        .padding(start = d.dp(12f), end = d.dp(4f)), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("%.4f MHz".format(b.hz / 1e6), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f))
                            Text(listOfNotNull(b.name.takeIf { it.isNotBlank() && it != b.mode.name }, app?.title, b.mode.name).joinToString(" · "),
                                color = Glass.muted, fontFamily = Mono, fontSize = d.sp(10f))
                        }
                        Box(Modifier.size(d.dp(44f)).clickable { com.rocketgod.mayhem.core.Bookmarks.remove(b) }, contentAlignment = Alignment.Center) {
                            Text("✕", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(14f))
                        }
                    }
                }
            }
        }
    }
}

private fun lerpC(a: Color, b: Color, k: Float): Color = androidx.compose.ui.graphics.lerp(a, b, k)
