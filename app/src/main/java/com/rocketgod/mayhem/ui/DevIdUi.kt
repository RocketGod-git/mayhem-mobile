package com.rocketgod.mayhem.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rocketgod.mayhem.core.DevCat
import com.rocketgod.mayhem.core.DevHit
import com.rocketgod.mayhem.core.DevIdAlerts
import com.rocketgod.mayhem.core.DevSighting
import com.rocketgod.mayhem.core.MayhemApp
import kotlinx.coroutines.delay

// ---- notable Bluetooth and Wi-Fi devices: the look the Flights app gives notable aircraft (web: main.ts devid UI) ----

/** A small category chip on the category color. */
@Composable
fun DevChip(cat: DevCat) {
    val d = rememberDims()
    val col = Color(cat.colorArgb)
    Text(cat.label, color = inkOn(col), fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(8f), maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(col).padding(horizontal = d.dp(5f), vertical = d.dp(1f)))
}

/** A card's left edge in the category color (nothing for an ordinary device). */
fun Modifier.devEdge(hit: DevHit?): Modifier = if (hit == null) this else {
    val col = Color(hit.cat.colorArgb)
    this.drawWithContent {
        drawContent()
        val w = 4.dp.toPx()
        drawRoundRect(col, size = Size(w, size.height), cornerRadius = CornerRadius(w / 2, w / 2))
    }
}

/** The reason line on a card: "LABEL · readable · reason" in the category color. */
@Composable
fun DevNoteLine(hit: DevHit) {
    val d = rememberDims()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        DevChip(hit.cat)
        Text("${hit.readable} · ${hit.reason}", color = Color(hit.cat.colorArgb), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** The detail panel's row for a notable device. */
fun devField(hit: DevHit?): List<Pair<String, String>> = if (hit == null) emptyList() else listOf("Notable" to "${hit.readable} · ${hit.reason} · ${hit.source}")

/** The same two-note rise the Flights app plays for a notable aircraft. */
suspend fun devChime() {
    runCatching {
        val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 70)
        tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 150); delay(300); tg.release()
    }
}

/**
 * The first-seen banner for [app] ("btle" or "wlan"): it collects the sightings, chimes, shows for 6.5 s, and a tap
 * hands the device's key to [onOpen].
 */
@Composable
fun DevBannerHost(app: String, glyph: MayhemApp, onOpen: (String) -> Unit) {
    var banner by remember { mutableStateOf<DevSighting?>(null) }
    LaunchedEffect(app) { DevIdAlerts.sightings.collect { s -> if (s.app == app) { banner = s; devChime() } } }
    LaunchedEffect(banner) { if (banner != null) { delay(6500); banner = null } }
    val s = banner ?: return
    val d = rememberDims()
    val col = Color(s.hit.cat.colorArgb)
    val shape = RoundedCornerShape(d.dp(10f))
    Row(Modifier.fillMaxWidth().padding(bottom = d.dp(6f)).clip(shape).background(col.copy(alpha = 0.18f)).border(1.dp, col, shape)
        .clickable { onOpen(s.key); banner = null }.padding(horizontal = d.dp(10f), vertical = d.dp(7f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        AppGlyph(glyph, col, Modifier.size(d.dp(18f)))
        DevChip(s.hit.cat)
        Text(s.title, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(13f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false))
        Text(s.hit.reason, color = Palette.ink.copy(alpha = 0.8f), fontFamily = Mono, fontSize = d.sp(10.5f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text("✕", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f), modifier = Modifier.clickable { banner = null }.padding(d.dp(2f)))
    }
}

/** Settings for the Bluetooth and Wi-Fi apps: tap a color to silence that kind's first-seen banner (quiet kinds have none). */
@Composable
fun DevAlertsRow() {
    val d = rememberDims()
    var tick by remember { mutableStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") tick
    Column(Modifier.fillMaxWidth().padding(horizontal = d.dp(14f), vertical = d.dp(8f))) {
        Text("Notable alerts", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Medium, fontSize = d.sp(13f))
        Text("A banner and chime the first time each kind of notable device is heard this session. Tap a color to turn it off. Home cams and health devices are listed, never announced.",
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f), modifier = Modifier.padding(top = 2.dp))
        Spacer(Modifier.height(d.dp(8f)))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            for (c in DevCat.ORDER) {
                if (c.quiet) continue
                val on = DevIdAlerts.isAlerted(c)
                val col = Color(c.colorArgb)
                val shape = RoundedCornerShape(6.dp)
                Text(c.label, color = if (on) inkOn(col) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(9f), maxLines = 1,
                    modifier = Modifier.clip(shape)
                        .background(if (on) col else Color.Transparent)
                        .border(1.dp, if (on) col else col.copy(alpha = 0.45f), shape)
                        .clickable { DevIdAlerts.setAlerted(c, !on); tick++ }
                        .padding(horizontal = d.dp(8f), vertical = d.dp(4f)))
            }
        }
    }
}
