package com.rocketgod.mayhem.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.LOCATION_WHY
import com.rocketgod.mayhem.core.LocationAsk
import com.rocketgod.mayhem.core.LocationGate
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Station

const val LOCATION_DENIED = "Location was not allowed."
const val LOCATION_BLOCKED = "Android will not ask again. Allow location for this app in its settings."

/** Why this screen wants your position, asked inside the screen: the system dialog comes only after the button. */
@Composable
fun LocationCard(app: MayhemApp?, modifier: Modifier = Modifier) {
    val why = app?.let { LOCATION_WHY[it] } ?: return
    val ctx = LocalContext.current
    val d = rememberDims()
    val rev by LocationGate.rev.collectAsState()
    val station by Station.info.collectAsState()
    // read again on every change the gate reports and on a grid set in Settings
    val ask = run { rev; station.grid; LocationGate.decide(ctx, app) }
    if (ask == LocationAsk.USE || ask == LocationAsk.MANUAL || ask == LocationAsk.HIDDEN) return
    val note = when (ask) { LocationAsk.DENIED -> LOCATION_DENIED; LocationAsk.BLOCKED -> LOCATION_BLOCKED; else -> null }
    Column(modifier.fillMaxWidth().padding(top = d.dp(8f)).panel(Palette.accent2).padding(d.dp(12f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Text("LOCATION", color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 2.sp)
        Text(why, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(12f))
        if (note != null) Text(note, color = Palette.danger, fontFamily = Mono, fontSize = d.sp(11f))
        Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Chip(if (ask == LocationAsk.BLOCKED) "OPEN APP SETTINGS" else "USE MY LOCATION", true, Palette.accent) { LocationGate.use(ctx, app) }
            Chip("NOT NOW", false, Palette.accent) { LocationGate.notNow(app) }
        }
    }
}
