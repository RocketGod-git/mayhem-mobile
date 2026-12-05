package com.rocketgod.mayhem.ui

import com.rocketgod.mayhem.core.Units
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The selected aircraft, vessel or station: a name bar with MAP and close, who or what it is one fact to a line, an
 * optional photo, and a grid of live readings. Nothing is cut short: every line and reading wraps to show in full.
 */
@Composable
fun DetailCard(
    title: String, sub: String, lines: List<String>, grid: List<Pair<String, String>>,
    onMap: (() -> Unit)?, onClose: () -> Unit, photo: ImageBitmap? = null,
    /** From the screen: a weight in its column, so the card shares the height with the map instead of taking it all. */
    modifier: Modifier = Modifier,
    /** An optional frame tint (a notable aircraft takes its category color); defaults to the gold accent. */
    frameColor: Color? = null,
    /** An optional badge drawn just under the title (the notable category chip and the reason it was flagged). */
    topBadge: (@Composable () -> Unit)? = null,
) {
    val d = rememberDims()
    val gold = Palette.accent2
    val frame = frameColor ?: gold
    // the card never takes the whole screen: past about 40% of the height it scrolls, so the map or list under it
    // keeps some room on a small phone
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.4f).dp
    Column(modifier.fillMaxWidth().padding(bottom = d.dp(6f)).heightIn(max = maxH).panel(frame).verticalScroll(rememberScrollState()).padding(d.dp(8f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = gold, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(15f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("  $sub", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                if (onMap != null) ToggleBox("MAP", false, gold) { onMap() }
                ToggleBox("✕", false, gold) { onClose() }
            }
        }
        topBadge?.let { Row(Modifier.fillMaxWidth().padding(top = d.dp(4f))) { it() } }
        Row(Modifier.fillMaxWidth().padding(top = d.dp(4f))) {
            Column(Modifier.weight(1f)) {
                lines.forEachIndexed { i, l ->
                    Text(l, color = if (i == 0) Palette.ink else Palette.ink.copy(alpha = 0.8f), fontFamily = Mono,
                        fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Normal, fontSize = d.sp(11f))
                }
            }
            if (photo != null) Image(photo, null, contentScale = ContentScale.Crop,
                modifier = Modifier.padding(start = d.dp(6f)).size(d.dp(96f), d.dp(64f)).clip(RoundedCornerShape(4.dp)))
        }
        val cols = if (d.wide) 3 else 2
        for (row in grid.chunked(cols)) {
            // a gap between the columns, so a long reading wraps inside its own column instead of running into the next
            Row(Modifier.fillMaxWidth().padding(top = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                for ((k, v) in row) Column(Modifier.weight(1f)) {
                    Text(k, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f), letterSpacing = 1.sp, maxLines = 1)
                    Text(v, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                }
                repeat(cols - row.size) { Column(Modifier.weight(1f)) {} }
            }
        }
    }
}

/** `now`, `12 s ago`, `3 min ago`. */
fun ageText(ms: Long): String = when {
    ms < 1000 -> "now"
    ms < 60_000 -> "${(ms / 1000.0).toInt()} s ago"
    else -> "${(ms / 60_000.0).toInt()} min ago"
}

/**
 * Distance and bearing from the phone, or why there is none. On land (APRS, Ham Map) in the units picked in Settings;
 * otherwise (Flights, Ships) in km and nautical miles, as aviation and marine read them.
 */
fun fromYou(home: Pair<Double, Double>?, lat: Double?, lon: Double?, land: Boolean = false): String {
    if (home == null) return "allow location to see"
    if (lat == null || lon == null) return "—"
    val (km, deg) = com.rocketgod.mayhem.core.ham.distanceBearing(home.first, home.second, lat, lon)
    if (land) return "${Units.fmtDist(km)} · ${Math.round(deg)}°"
    val other = "%.0f nmi".format(km * 0.539957)
    return "%s km · %s · %d°".format(if (km < 10) "%.1f".format(km) else "%.0f".format(km), other, deg.toInt())
}

/** The time of day, for "first heard". */
fun clockOf(ms: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms))
