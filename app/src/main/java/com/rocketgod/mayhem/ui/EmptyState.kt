package com.rocketgod.mayhem.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.MayhemApp
import java.util.Locale

/**
 * What an empty list or card stage says, centered: the app's glyph, what it is waiting for, and one or two concrete
 * things to try. Keyed by app (and a few sub-lists). Twin of the web app's EMPTY table and emptyState().
 */
internal val EMPTY: Map<String, Triple<MayhemApp, String, List<String>>> = mapOf(
    "prowl" to Triple(MayhemApp.PROWL, "Nothing heard yet", listOf("Press HUNT: it lands on anyone talking and moves on when they stop", "A wider SPAN watches more at once; a narrower one hears weak voices better")),
    "search" to Triple(MayhemApp.SEARCH, "No active frequencies yet", listOf("Pick a range above: AIR 118–137 and 2m 144–148 are busy almost everywhere", "Set ABOVE to +10 dB to catch weaker signals")),
    "capture" to Triple(MayhemApp.CAPTURE, "No captures yet", listOf("Tune to a signal and press ● REC", "Keep it short: 2 Msps fills about 4 MB a second")),
    "hd" to Triple(MayhemApp.HD, "No HD stations yet", listOf("AUTO finds the stations across the FM band, then visits the strong ones from the bottom up until each fills in", "Most big FM stations in the US are hybrid: name, songs, logos and album art come in within a minute or two", "Each program (HD1 to HD8) plays its digital audio; HD1 plays the analog FM until its digital is ready")),
    "vdl2" to Triple(MayhemApp.VDL2, "Waiting for VDL2 messages", listOf("Every VDL2 channel from 136.10 to 136.975 MHz is decoded at once; 136.975 is the common one", "Aircraft talk to ground stations every few minutes, more near an airport; an antenna that sees the sky hears them 200 miles out")),
    "hfdl" to Triple(MayhemApp.HFDL, "Waiting for HFDL messages", listOf("Every HFDL frequency inside the span is decoded at once, picked for where you are and the time of day", "Each ground station sends a squitter about every 32 s on every frequency it uses, and aircraft answer from thousands of kilometers away", "HF wants an antenna outdoors, a long wire or a loop, away from the house wiring")),
    "acars" to Triple(MayhemApp.ACARS, "Waiting for ACARS messages", listOf("Aircraft send them every few minutes; 131.550 is the busiest US channel", "Near an airport, or with an antenna that sees the sky, you hear aircraft up to 200 miles out")),
    "btle" to Triple(MayhemApp.BTLE, "Waiting for BLE advertisements", listOf("Phones, earbuds and watches advertise several times a second: start on CH 37", "BLE is low power: hold the radio within a few meters of a device")),
    "wlan" to Triple(MayhemApp.WLAN, "Nothing heard yet", listOf("SWEEP visits the 2.4 GHz channels and 2480 MHz, plus the 5 GHz channels on a radio that reaches past 5 GHz, under half a second each; routers beacon ten times a second", "Only frames centered on the tuned channel decode, so each network shows up on its own channel", "Zigbee and Thread nodes talk less often than routers, leave it running")),
    "cell" to Triple(MayhemApp.CELL, "No alerts yet", listOf("Wireless Emergency Alerts and ETWS warnings ride in SIB12 and SIB10/11: carriers send them only while an alert is active", "Every alert heard is kept here, newest first, until you clear it", "Alerts need the whole carrier in the span: a HackRF")),
    "cellcards" to Triple(MayhemApp.CELL, "No cells yet", listOf("AUTO sweeps the LTE downlink bands and stops on each carrier it finds", "A cell appears within a second of its carrier being tuned; SIB1 and the other SIBs follow over a few seconds", "5G NR cells show their PCI and MIB as the sweep passes their sync block (a HackRF)")),
    "lora" to Triple(MayhemApp.LORA, "No nodes yet", listOf("Meshtastic nodes beacon about every 15 minutes: leave it running", "AREA picks where you are; a HackRF hears 10 MHz of its channels at once, and steps down by itself if the radio drops samples")),
    "uat" to Triple(MayhemApp.UAT, "No towers yet", listOf("FAA ground towers send weather on 978 MHz in the US: an outdoor or window antenna helps", "Aircraft with UAT transponders show up here too, mostly small planes below 18,000 ft")),
    "atsc" to Triple(MayhemApp.ATSC, "No stations yet", listOf("AUTO looks at every channel for an ATSC pilot and stays on each station it finds", "An antenna up high, or outside, hears stations 60+ miles away", "A HackRF decodes the channels, the guide and a picture of each; an RTL-SDR finds the stations")),
    "satcom" to Triple(MayhemApp.SATCOM, "Waiting for the satellite", listOf("This needs an L-band patch antenna and an LNA (1525 to 1560 MHz): a stock antenna hears nothing up here", "Aim the patch at the Inmarsat satellite for your ocean region, toward the equator, with a clear view of the sky", "EGC: the NCS carrier is on all the time; safety broadcasts come every few minutes", "AERO: tap a P-channel carrier on the waterfall, about 1545 to 1555 MHz")),
    "sondes" to Triple(MayhemApp.SONDES, "No weather balloons yet", listOf("Weather services launch around 00:00 and 12:00 UTC; a sonde climbs for about 90 minutes and is heard 200+ miles out", "Every type is decoded on its own: leave it running and they show up")),
    "loramsg" to Triple(MayhemApp.LORA, "No messages yet", listOf("Text on the default Meshtastic and MeshCore public channels shows up here", "Names and positions arrive first; messages are rarer")),
    "ham" to Triple(MayhemApp.HAM, "Nothing open", listOf("Every channel in the span is watched; one that opens shows up here with its tone", "Try 2 m near 146.520, or set the threshold to +6 dB")),
    "js8" to Triple(MayhemApp.JS8, "No JS8 yet", listOf("Tune a JS8 frequency in USB and messages show here as they are heard", "40 m (7.078) and 20 m (14.078) are the busiest", "Every speed is decoded at once, Slow, Normal, Fast and Turbo")),
    "hamplus" to Triple(MayhemApp.HAMPLUS, "Nothing on the air yet", listOf("Every channel that keys up shows up here at once, repeaters, simplex and their inputs", "Each transmission is recorded, so a tap on it later plays it back", "AUTO looks at 10 m, 6 m, 2 m, 1.25 m and 70 cm and stays where the voice is", "A HackRF at 8 MHz hears all of 2 m at once")),
    "gmrs" to Triple(MayhemApp.GMRS, "Nothing on the air yet", listOf("All 30 FRS and GMRS channels are heard at once: 1 to 22 and the eight repeater inputs, 467.550 to 467.725", "Each keyup is played, logged and kept with its tone; one through a repeater shows the repeater and both tones", "Morse IDs are read and their callsigns listed; MDC-1200, FleetSync and other data bursts are flagged", "A HackRF at 8 MS/s hears all 30; an RTL-SDR hears the 15 channels at 462 MHz (1 to 7 and 15 to 22)")),
    "murs" to Triple(MayhemApp.GMRS, "Nothing on the air yet", listOf("All five MURS channels are heard at once: 151.820, 151.880, 151.940, 154.570 and 154.600", "Each keyup is played, logged and kept with its tone, its Morse ID and any data burst", "A HackRF at 4 MS/s hears all five; an RTL-SDR hears the three at 151 MHz")),
    "cb" to Triple(MayhemApp.CB, "Nothing on the air yet", listOf("All 40 channels are heard at once, each in its own mode", "A channel opens on a voice, so a steady carrier from a charger or a computer stays shut", "Daytime skip brings far stations, and the activity map shows when the band opens", "A HackRF at 2 MS/s or an RTL-SDR at 2.4 MS/s hears the whole band")),
    "fleet" to Triple(MayhemApp.FLEET, "No trunked systems yet", listOf("Control channels send all the time, so a system shows up within seconds of its band being in the span", "Every call granted jumps to the top while it is on the air", "AUTO steps through the land mobile bands (${com.rocketgod.mayhem.core.fleet.FleetProcessor.BANDS.joinToString(", ") { when (it.label) { "T-BAND" -> "T-band"; "VHF LO" -> "136"; "VHF" -> "148 to 174"; "FEDERAL" -> "380 to 420 federal"; "TETRA" -> "TETRA 380 to 430"; else -> it.label } }} MHz), never a ham band, and stays on the band where clear voice is heard; pick a band to stay on it", "A HackRF at 8 or 20 MHz hears a whole site at once")),
    "ert" to Triple(MayhemApp.ERT, "No meters yet", listOf("Meters report every 30 s to a few minutes: give it a minute", "Most meters sit at 908–924 MHz: the 19.2 MHz span covers them", "In Europe, wireless M-Bus meters sit at 868 MHz: try 868.6 EU")),
    "military" to Triple(MayhemApp.MILITARY, "Nothing heard yet", listOf("HFGCS voice comes and goes: a few transmissions an hour is normal, 8992 and 11175 kHz are on day and night", "ALE calls are short bursts heard anywhere in the HF span, leave it running", "HF needs an antenna outside, a long wire does well", "MIL AIR UHF steps through 225 to 400 MHz and lists every channel heard, 243.000 is GUARD")),
    "airband" to Triple(MayhemApp.AIRBAND, "Nothing on the air yet", listOf("Every voice channel in the span is heard at once, AM, each with its own squelch", "Pick an airport to hear its tower, ground, approach and ATIS, or scan the whole band", "A HackRF at up to 20 MS/s hears most of 118 to 137 MHz, an RTL-SDR at 2.4 MS/s an airport's channels")),
    "adsb" to Triple(MayhemApp.ADSB, "No aircraft yet", listOf("Aircraft send on 1090 MHz several times a second: a window with a view of the sky helps", "A 1090 MHz antenna (about 6.9 cm) reaches 100+ miles")),
    "ais" to Triple(MayhemApp.AIS, "No vessels yet", listOf("Ships under way report every 2–10 s, at anchor every 3 minutes", "AIS is VHF: you need a line of sight to the water")),
    "aprs" to Triple(MayhemApp.APRS, "No stations yet", listOf("North America uses 144.390 MHz: cars and digipeaters beacon every few minutes", "An antenna up high hears much farther")),
    "protopirate" to Triple(MayhemApp.PROTOPIRATE, "No key fobs heard yet", listOf("Press a key fob near the antenna: lock, unlock, trunk or panic", "433.92 also hears Ford on 434.25 and VAG on 434.42; most US cars use 315", "HOP takes turns between 315 and 433.92")),
    "analyzer" to Triple(MayhemApp.ANALYZER, "No bursts yet", listOf("Press a key fob or a remote near the antenna", "Or IMPORT an I/Q, WAV, SigMF or sound recording, a .sub, or a session (.mmanalyzer)")),
    "pager" to Triple(MayhemApp.PAGER, "No pages yet", listOf("US FLEX networks sit around 929–932 MHz: try the presets", "POCSAG is common on 152–158 and 466 MHz")),
)

/**
 * The empty state for [key], centered in [modifier]'s area: the glyph (44 dp, the accent leaning toward muted), the
 * title in capitals, the tips each after an accent arrow. A key with no entry shows [title] (or "listening…") alone.
 */
@Composable
fun EmptyState(key: String, modifier: Modifier = Modifier, accent: Color = Palette.accent, title: String? = null, tips: List<String>? = null,
               note: String? = null) {
    val d = rememberDims()
    val e = EMPTY[key]
    // centered in the area it is given; an area too short for it scrolls rather than cutting the tips off
    BoxWithConstraints(modifier.heightIn(min = d.dp(180f))) {
        // (only a bounded area scrolls: inside a list or a scrolling column it simply takes its height)
        val fill = if (constraints.hasBoundedHeight) Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight) else Modifier
        Column(Modifier.fillMaxWidth().then(fill).padding(horizontal = d.dp(16f), vertical = d.dp(18f)),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(d.dp(8f), Alignment.CenterVertically)) {
        if (e == null) {
            Text(title ?: "listening…", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), textAlign = TextAlign.Center)
            return@Column
        }
            AppGlyph(e.first, lerp(Palette.muted, accent, 0.7f), Modifier.size(d.dp(44f)).alpha(0.9f))
            Text((title ?: e.second).uppercase(Locale.US), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f),
                letterSpacing = 0.8.sp, textAlign = TextAlign.Center)
            Column(Modifier.widthIn(max = d.dp(420f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f)), horizontalAlignment = Alignment.CenterHorizontally) {
                for (t in tips ?: e.third) Text(buildAnnotatedString {
                    withStyle(SpanStyle(color = accent)) { append("→ ") }
                    append(t)
                }, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), lineHeight = d.sp(16f), textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth())
            }
            // the app's longer note goes inside the card, so the card stays put and only its text scrolls
            if (note != null) Text(note, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f),
                modifier = Modifier.widthIn(max = d.dp(420f)).padding(top = d.dp(10f)))
        }
    }
}
