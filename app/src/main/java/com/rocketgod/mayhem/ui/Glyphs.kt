package com.rocketgod.mayhem.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import com.rocketgod.mayhem.core.MayhemApp
import kotlin.math.cos
import kotlin.math.sin

/** Line-art glyph for each app, in normalised 0..1 coordinates. */
@Composable
fun AppGlyph(app: MayhemApp, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val s = if (w < h) w else h
        val ox = (w - s) / 2f; val oy = (h - s) / 2f
        fun p(x: Float, y: Float) = Offset(ox + x * s, oy + y * s)
        fun Path.m(x: Float, y: Float) { val o = p(x, y); moveTo(o.x, o.y) }
        fun Path.l(x: Float, y: Float) { val o = p(x, y); lineTo(o.x, o.y) }
        fun Path.q(cx: Float, cy: Float, x: Float, y: Float) { val c = p(cx, cy); val o = p(x, y); quadraticTo(c.x, c.y, o.x, o.y) }
        val path = Path()
        val circles = ArrayList<Triple<Float, Float, Float>>()
        var dot: Triple<Float, Float, Float>? = null
        when (app) {
            MayhemApp.HAM -> {
                path.m(0.5f, 0.92f); path.l(0.5f, 0.14f)
                path.m(0.24f, 0.22f); path.l(0.76f, 0.22f)
                path.m(0.3f, 0.36f); path.l(0.7f, 0.36f)
                path.m(0.36f, 0.5f); path.l(0.64f, 0.5f)
                path.m(0.34f, 0.92f); path.l(0.66f, 0.92f)
            }
            MayhemApp.HAMPLUS -> {
                // HAM+: a repeater mast hearing on every side at once, and a plus
                path.m(0.42f, 0.9f); path.l(0.42f, 0.36f); path.m(0.28f, 0.9f); path.l(0.56f, 0.9f)
                path.m(0.42f, 0.56f); path.l(0.32f, 0.9f); path.m(0.42f, 0.56f); path.l(0.52f, 0.9f)
                circles.add(Triple(0.42f, 0.32f, 0.04f))
                for ((r, a0, a1) in listOf(Triple(0.14, 145.0, 215.0), Triple(0.26, 150.0, 210.0), Triple(0.14, -35.0, 35.0), Triple(0.26, -30.0, 30.0))) {
                    var a = a0; var first = true
                    while (a <= a1 + 1e-6) { val x = 0.42f + r.toFloat() * cos(Math.toRadians(a)).toFloat(); val y = 0.32f + r.toFloat() * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 7.0 }
                }
                path.m(0.8f, 0.04f); path.l(0.8f, 0.26f); path.m(0.69f, 0.15f); path.l(0.91f, 0.15f)
            }
            MayhemApp.JS8 -> {
                // JS8: a chat bubble holding a run of 8-FSK tone steps
                path.m(0.14f, 0.16f); path.l(0.86f, 0.16f); path.q(0.92f, 0.16f, 0.92f, 0.22f); path.l(0.92f, 0.60f); path.q(0.92f, 0.66f, 0.86f, 0.66f)
                path.l(0.42f, 0.66f); path.l(0.24f, 0.84f); path.l(0.24f, 0.66f); path.l(0.14f, 0.66f); path.q(0.08f, 0.66f, 0.08f, 0.60f)
                path.l(0.08f, 0.22f); path.q(0.08f, 0.16f, 0.14f, 0.16f); path.close()
                path.m(0.20f, 0.50f); path.l(0.31f, 0.50f); path.l(0.31f, 0.32f); path.l(0.42f, 0.32f); path.l(0.42f, 0.44f); path.l(0.53f, 0.44f)
                path.l(0.53f, 0.26f); path.l(0.64f, 0.26f); path.l(0.64f, 0.40f); path.l(0.75f, 0.40f); path.l(0.75f, 0.34f); path.l(0.82f, 0.34f)
            }
            MayhemApp.SAT -> {
                // a body with two solar panels, and the arc of its downlink
                path.m(0.40f, 0.40f); path.l(0.60f, 0.40f); path.l(0.60f, 0.60f); path.l(0.40f, 0.60f); path.close()
                path.m(0.10f, 0.44f); path.l(0.32f, 0.44f); path.l(0.32f, 0.56f); path.l(0.10f, 0.56f); path.close()
                path.m(0.68f, 0.44f); path.l(0.90f, 0.44f); path.l(0.90f, 0.56f); path.l(0.68f, 0.56f); path.close()
                path.m(0.32f, 0.50f); path.l(0.40f, 0.50f); path.m(0.60f, 0.50f); path.l(0.68f, 0.50f)
                path.m(0.50f, 0.60f); path.l(0.50f, 0.70f)
                var a = 200.0; var first = true
                while (a <= 340.0) { val x = 0.5f + 0.2f * cos(Math.toRadians(a)).toFloat(); val y = 0.9f + 0.2f * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 10.0 }
            }
            MayhemApp.PROTOPIRATE -> {
                // ProtoPirate: a key fob on its ring, four buttons
                path.m(0.36f, 0.30f); path.l(0.64f, 0.30f); path.q(0.74f, 0.30f, 0.74f, 0.40f); path.l(0.74f, 0.82f); path.q(0.74f, 0.92f, 0.64f, 0.92f)
                path.l(0.36f, 0.92f); path.q(0.26f, 0.92f, 0.26f, 0.82f); path.l(0.26f, 0.40f); path.q(0.26f, 0.30f, 0.36f, 0.30f); path.close()
                path.m(0.50f, 0.30f); path.l(0.50f, 0.23f)
                circles.add(Triple(0.50f, 0.15f, 0.08f))
                for ((x, y) in listOf(0.41f to 0.50f, 0.59f to 0.50f, 0.41f to 0.70f, 0.59f to 0.70f)) circles.add(Triple(x, y, 0.05f))
            }
            MayhemApp.DEVICES -> {
                // a house, and what it says about itself on the air
                path.m(0.22f, 0.88f); path.l(0.22f, 0.54f); path.l(0.50f, 0.32f); path.l(0.78f, 0.54f); path.l(0.78f, 0.88f); path.close()
                path.m(0.44f, 0.88f); path.l(0.44f, 0.70f); path.l(0.56f, 0.70f); path.l(0.56f, 0.88f)
                for (r in floatArrayOf(0.12f, 0.22f)) {
                    var a = -150.0; var first = true
                    while (a <= -30.0) { val x = 0.5f + r * cos(Math.toRadians(a)).toFloat(); val y = 0.32f + r * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 10.0 }
                }
            }
            MayhemApp.AUDIO -> {
                path.m(0.05f, 0.5f)
                for (i in 0..40) {
                    val env = sin(Math.PI * i / 40.0).toFloat()
                    path.l(0.05f + 0.9f * i / 40f, 0.5f + 0.38f * env * sin(i * 0.9).toFloat())
                }
            }
            MayhemApp.HD -> {
                // a broadcast mast with the digital sidebands as two blocks either side of its carrier
                path.m(0.5f, 0.3f); path.l(0.36f, 0.92f); path.m(0.5f, 0.3f); path.l(0.64f, 0.92f); path.m(0.41f, 0.7f); path.l(0.59f, 0.7f)
                path.m(0.08f, 0.22f); path.l(0.28f, 0.22f); path.l(0.28f, 0.44f); path.l(0.08f, 0.44f); path.close()
                path.m(0.72f, 0.22f); path.l(0.92f, 0.22f); path.l(0.92f, 0.44f); path.l(0.72f, 0.44f); path.close()
                var a = 200.0; var first = true
                while (a <= 340.0) { val x = 0.5f + 0.12f * cos(Math.toRadians(a)).toFloat(); val y = 0.3f + 0.12f * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 14.0 }
                circles.add(Triple(0.5f, 0.3f, 0.04f))
            }
            MayhemApp.AIRBAND -> {
                // Airband: a control tower, its cab on a shaft, and the call going out from it
                path.m(0.3f, 0.3f); path.l(0.7f, 0.3f); path.l(0.64f, 0.46f); path.l(0.36f, 0.46f); path.close()
                path.m(0.44f, 0.46f); path.l(0.42f, 0.94f); path.m(0.56f, 0.46f); path.l(0.58f, 0.94f); path.m(0.3f, 0.94f); path.l(0.7f, 0.94f)
                path.m(0.5f, 0.3f); path.l(0.5f, 0.2f)
                for (r in listOf(0.1, 0.2)) {
                    var a = 220.0; var first = true
                    while (a <= 320.0) { val x = 0.5f + r.toFloat() * cos(Math.toRadians(a)).toFloat(); val y = 0.22f + r.toFloat() * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 10.0 }
                }
            }
            MayhemApp.ADSB -> {
                path.m(0.5f, 0.06f); path.l(0.5f, 0.92f)
                path.m(0.06f, 0.52f); path.l(0.5f, 0.38f); path.l(0.94f, 0.52f)
                path.m(0.3f, 0.9f); path.l(0.5f, 0.78f); path.l(0.7f, 0.9f)
            }
            MayhemApp.AIS -> {
                path.m(0.08f, 0.6f); path.l(0.92f, 0.6f); path.l(0.78f, 0.84f); path.l(0.22f, 0.84f); path.close()
                path.m(0.5f, 0.6f); path.l(0.5f, 0.14f)
                path.m(0.5f, 0.2f); path.l(0.72f, 0.42f); path.l(0.5f, 0.42f)
                path.m(0.08f, 0.94f)
                for (i in 0..12) path.l(0.08f + 0.84f * i / 12f, 0.94f + 0.03f * sin(i * 1.6).toFloat())
            }
            MayhemApp.APRS -> {
                path.m(0.5f, 0.12f); path.l(0.28f, 0.92f)
                path.m(0.5f, 0.12f); path.l(0.72f, 0.92f)
                path.m(0.38f, 0.55f); path.l(0.62f, 0.55f)
                path.m(0.33f, 0.74f); path.l(0.67f, 0.74f)
                for (r in floatArrayOf(0.14f, 0.24f)) {
                    var a = -150.0; var first = true
                    while (a <= -30.0) {
                        val x = 0.5f + r * cos(Math.toRadians(a)).toFloat(); val y = 0.14f + r * sin(Math.toRadians(a)).toFloat()
                        if (first) { path.m(x, y); first = false } else path.l(x, y)
                        a += 10.0
                    }
                }
            }
            MayhemApp.PAGER -> {
                val a = p(0.12f, 0.28f); val b = p(0.88f, 0.76f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.06f, s * 0.06f))
                path.m(0.22f, 0.42f); path.l(0.78f, 0.42f)
                path.m(0.22f, 0.54f); path.l(0.6f, 0.54f)
                path.m(0.7f, 0.66f); path.l(0.78f, 0.66f)
            }
            MayhemApp.VDL2, MayhemApp.HFDL -> {
                // the ACARS envelope with a data trace across it
                val a = p(0.1f, 0.3f); val b = p(0.9f, 0.78f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.06f, s * 0.06f))
                path.m(0.22f, 0.66f); path.l(0.36f, 0.44f); path.l(0.5f, 0.6f); path.l(0.64f, 0.4f); path.l(0.78f, 0.56f)
                path.m(0.5f, 0.06f); path.l(0.5f, 0.2f); path.m(0.38f, 0.14f); path.l(0.62f, 0.14f)
            }
            MayhemApp.ACARS -> {
                val a = p(0.1f, 0.3f); val b = p(0.9f, 0.78f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.06f, s * 0.06f))
                path.m(0.1f, 0.32f); path.l(0.5f, 0.56f); path.l(0.9f, 0.32f)
                path.m(0.5f, 0.06f); path.l(0.5f, 0.2f); path.m(0.38f, 0.14f); path.l(0.62f, 0.14f)
            }
            MayhemApp.MILITARY -> {
                // Military: three rank chevrons under the call going out (the web's glyph)
                for (k in 0 until 3) { val y = 0.5f + 0.18f * k; path.m(0.18f, y); path.l(0.5f, y - 0.18f); path.l(0.82f, y) }
                for ((r, a0, a1) in listOf(Triple(0.12, 200.0, 340.0), Triple(0.24, 210.0, 330.0))) {
                    var a = a0; var first = true
                    while (a <= a1) { val x = 0.5f + r.toFloat() * cos(Math.toRadians(a)).toFloat(); val y = 0.26f + r.toFloat() * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 10.0 }
                }
            }
            MayhemApp.TRAINS -> {
                // a locomotive head-on: the cab, its windshield, two headlights, and the rails running away under it
                val a = p(0.24f, 0.08f); val b = p(0.76f, 0.7f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.1f, s * 0.1f))
                path.m(0.32f, 0.2f); path.l(0.68f, 0.2f); path.l(0.68f, 0.38f); path.l(0.32f, 0.38f); path.l(0.32f, 0.2f)
                circles.add(Triple(0.36f, 0.56f, 0.05f)); circles.add(Triple(0.64f, 0.56f, 0.05f))
                path.m(0.38f, 0.7f); path.l(0.16f, 0.94f); path.m(0.62f, 0.7f); path.l(0.84f, 0.94f)
                path.m(0.3f, 0.82f); path.l(0.7f, 0.82f)
            }
            MayhemApp.FLEET, MayhemApp.CB -> {
                // Dispatch (and CB): a handheld radio, its speaker grille, and the call going out from it
                val a = p(0.24f, 0.32f); val b = p(0.60f, 0.92f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.06f, s * 0.06f))
                path.m(0.32f, 0.32f); path.l(0.32f, 0.08f)
                path.m(0.32f, 0.5f); path.l(0.52f, 0.5f); path.m(0.32f, 0.62f); path.l(0.52f, 0.62f); path.m(0.32f, 0.74f); path.l(0.52f, 0.74f)
                for (r in listOf(0.16, 0.30)) {
                    var a = -40.0; var first = true
                    while (a <= 40.0) { val x = 0.6f + r.toFloat() * cos(Math.toRadians(a)).toFloat(); val y = 0.52f + r.toFloat() * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 10.0 }
                }
            }
            MayhemApp.GMRS -> {
                // GMRS: a family handheld, its stubby antenna and a channel readout over the speaker
                val a = p(0.24f, 0.30f); val b = p(0.68f, 0.92f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.06f, s * 0.06f))
                path.m(0.34f, 0.30f); path.l(0.34f, 0.14f)
                path.m(0.32f, 0.40f); path.l(0.60f, 0.40f); path.l(0.60f, 0.52f); path.l(0.32f, 0.52f); path.l(0.32f, 0.40f)
                path.m(0.34f, 0.64f); path.l(0.58f, 0.64f); path.m(0.34f, 0.74f); path.l(0.58f, 0.74f); path.m(0.34f, 0.84f); path.l(0.58f, 0.84f)
                var a0 = -40.0; var first = true
                while (a0 <= 40.0) { val x = 0.68f + 0.14f * cos(Math.toRadians(a0)).toFloat(); val y = 0.44f + 0.14f * sin(Math.toRadians(a0)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a0 += 10.0 }
            }
            MayhemApp.CELL -> {
                // a lattice mast with its antennas, waves going out to both sides
                path.m(0.5f, 0.3f); path.l(0.34f, 0.92f); path.m(0.5f, 0.3f); path.l(0.66f, 0.92f)
                path.m(0.41f, 0.66f); path.l(0.59f, 0.66f); path.m(0.37f, 0.8f); path.l(0.63f, 0.8f); path.m(0.45f, 0.48f); path.l(0.55f, 0.48f)
                for ((r, a0, a1, st) in listOf(listOf(0.14, 140.0, 220.0, 16.0), listOf(0.26, 145.0, 215.0, 14.0), listOf(0.14, -40.0, 40.0, 16.0), listOf(0.26, -35.0, 35.0, 14.0))) {
                    var a = a0; var first = true
                    while (a <= a1 + 1e-6) { val x = 0.5f + r.toFloat() * cos(Math.toRadians(a)).toFloat(); val y = 0.26f + r.toFloat() * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += st }
                }
                circles.add(Triple(0.5f, 0.26f, 0.04f))
            }
            MayhemApp.UAT -> {
                // a small plane over a cloud
                path.m(0.5f, 0.06f); path.l(0.5f, 0.46f); path.m(0.28f, 0.26f); path.l(0.5f, 0.18f); path.l(0.72f, 0.26f)
                path.m(0.41f, 0.46f); path.l(0.5f, 0.4f); path.l(0.59f, 0.46f)
                circles.add(Triple(0.3f, 0.76f, 0.1f)); circles.add(Triple(0.46f, 0.7f, 0.15f)); circles.add(Triple(0.66f, 0.74f, 0.12f))
                path.m(0.2f, 0.86f); path.l(0.8f, 0.86f)
            }
            MayhemApp.ATSC -> {
                // a TV set on its feet, rabbit ears up, a picture on the screen and two knobs
                val a = p(0.08f, 0.34f); val b = p(0.92f, 0.84f)
                path.addRoundRect(RoundRect(a.x, a.y, b.x, b.y, s * 0.04f, s * 0.04f))
                path.m(0.18f, 0.42f); path.l(0.7f, 0.42f); path.l(0.7f, 0.76f); path.l(0.18f, 0.76f); path.l(0.18f, 0.42f)
                path.m(0.5f, 0.34f); path.l(0.34f, 0.1f); path.m(0.5f, 0.34f); path.l(0.68f, 0.12f)
                path.m(0.3f, 0.84f); path.l(0.24f, 0.94f); path.m(0.7f, 0.84f); path.l(0.76f, 0.94f)
                path.m(0.22f, 0.7f); path.l(0.36f, 0.54f); path.l(0.46f, 0.64f); path.l(0.56f, 0.5f); path.l(0.66f, 0.62f)
                circles.add(Triple(0.81f, 0.48f, 0.04f)); circles.add(Triple(0.81f, 0.62f, 0.04f))
            }
            MayhemApp.SATCOM -> {
                // a dish with its feed, looking up at a geostationary satellite
                path.m(0.14f, 0.40f); path.q(0.22f, 0.82f, 0.64f, 0.78f); path.close()
                path.m(0.39f, 0.59f); path.l(0.66f, 0.32f)
                path.m(0.40f, 0.78f); path.l(0.34f, 0.94f); path.l(0.62f, 0.94f); path.l(0.56f, 0.78f)
                circles.add(Triple(0.66f, 0.32f, 0.04f))
                var a = -120.0; var first = true
                while (a <= 30.0 + 1e-6) { val x = 0.66f + 0.14f * cos(Math.toRadians(a)).toFloat(); val y = 0.32f + 0.14f * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += 10.0 }
            }
            MayhemApp.SONDES -> {
                // a balloon on its line, the sonde hanging under it
                circles.add(Triple(0.5f, 0.3f, 0.22f))
                path.m(0.5f, 0.52f); path.l(0.5f, 0.74f)
                path.m(0.4f, 0.74f); path.l(0.6f, 0.74f); path.l(0.6f, 0.92f); path.l(0.4f, 0.92f); path.close()
                path.m(0.44f, 0.81f); path.l(0.56f, 0.81f)
            }
            MayhemApp.PROWL -> {
                // a cat's eye: two arcs meeting at the corners, and a slit pupil
                for ((cy, a0, a1) in listOf(Triple(0.648f, -158.8, -21.2), Triple(0.352f, 21.2, 158.8))) {
                    var a = a0; var first = true
                    while (a <= a1 + 0.01) { val x = 0.5f + 0.408f * cos(Math.toRadians(a)).toFloat(); val y = cy + 0.408f * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += (a1 - a0) / 12 }
                }
                for (k in 0..12) { val t = k / 12f; val x = 0.5f + 0.07f * sin(Math.PI * t).toFloat(); val y = 0.30f + 0.40f * t; if (k == 0) path.m(x, y) else path.l(x, y) }
                for (k in 1..12) { val t = 1f - k / 12f; path.l(0.5f - 0.07f * sin(Math.PI * t).toFloat(), 0.30f + 0.40f * t) }
            }
            MayhemApp.ERT -> {
                var a = 150.0; var first = true
                while (a <= 390.0) {
                    val x = 0.5f + 0.38f * cos(Math.toRadians(a)).toFloat(); val y = 0.55f + 0.38f * sin(Math.toRadians(a)).toFloat()
                    if (first) { path.m(x, y); first = false } else path.l(x, y)
                    a += 10.0
                }
                path.m(0.5f, 0.55f); path.l(0.74f, 0.3f)
                dot = Triple(0.5f, 0.55f, 0.05f)
            }
            MayhemApp.LORA -> {
                // three up-chirps, each sweeping the band and wrapping
                path.m(0.1f, 0.8f); path.l(0.37f, 0.2f); path.l(0.37f, 0.8f); path.l(0.63f, 0.2f); path.l(0.63f, 0.8f); path.l(0.9f, 0.2f)
            }
            MayhemApp.WLAN -> {
                // the Wi-Fi fan: three arcs over a dot
                for ((r, st) in listOf(0.20 to 15.0, 0.40 to 9.0, 0.60 to 6.0)) {
                    var a = 225.0; var first = true
                    while (a <= 315.0 + 1e-6) { val x = 0.5f + r.toFloat() * cos(Math.toRadians(a)).toFloat(); val y = 0.8f + r.toFloat() * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += st }
                }
                dot = Triple(0.5f, 0.8f, 0.06f)
            }
            MayhemApp.BTLE -> {
                path.m(0.32f, 0.3f); path.l(0.68f, 0.68f); path.l(0.5f, 0.88f); path.l(0.5f, 0.12f); path.l(0.68f, 0.32f); path.l(0.32f, 0.7f)
            }
            MayhemApp.LOOKING_GLASS -> {
                circles.add(Triple(0.42f, 0.42f, 0.26f))
                path.m(0.61f, 0.61f); path.l(0.9f, 0.9f)
                path.m(0.28f, 0.42f)
                for (i in 0..10) path.l(0.28f + 0.28f * i / 10f, 0.42f - 0.12f * sin(i * 1.1).toFloat())
            }
            MayhemApp.SEARCH -> {
                circles.add(Triple(0.5f, 0.5f, 0.3f))
                path.m(0.5f, 0.08f); path.l(0.5f, 0.3f)
                path.m(0.5f, 0.7f); path.l(0.5f, 0.92f)
                path.m(0.08f, 0.5f); path.l(0.3f, 0.5f)
                path.m(0.7f, 0.5f); path.l(0.92f, 0.5f)
                dot = Triple(0.5f, 0.5f, 0.05f)
            }
            MayhemApp.SPECTRUM -> {
                // a spectrum peak over a baseline, a marker chevron over it: a bench analyzer's screen
                path.m(0.08f, 0.86f); path.l(0.92f, 0.86f)
                val xs = floatArrayOf(0.08f, 0.26f, 0.34f, 0.40f, 0.46f, 0.50f, 0.54f, 0.60f, 0.66f, 0.74f, 0.92f)
                val ys = floatArrayOf(0.78f, 0.76f, 0.72f, 0.60f, 0.28f, 0.18f, 0.28f, 0.60f, 0.72f, 0.76f, 0.78f)
                path.m(xs[0], ys[0]); for (i in 1 until xs.size) path.l(xs[i], ys[i])
                path.m(0.42f, 0.04f); path.l(0.50f, 0.11f); path.l(0.58f, 0.04f)
            }
            MayhemApp.ANALYZER -> {
                // a square-wave pulse train over a baseline
                val xs = floatArrayOf(0.08f, 0.22f, 0.22f, 0.36f, 0.36f, 0.46f, 0.46f, 0.54f, 0.54f, 0.66f, 0.66f, 0.84f, 0.84f, 0.92f)
                val ys = floatArrayOf(0.70f, 0.70f, 0.32f, 0.32f, 0.70f, 0.70f, 0.32f, 0.32f, 0.70f, 0.70f, 0.32f, 0.32f, 0.70f, 0.70f)
                path.m(xs[0], ys[0]); for (i in 1 until xs.size) path.l(xs[i], ys[i])
                path.m(0.08f, 0.86f); path.l(0.92f, 0.86f)
            }
            MayhemApp.LIVE_EYE -> {
                // an eye diagram: the traces crossing at the two symbol edges, open between them, the sample point in the middle
                path.m(0.18f, 0.5f); path.q(0.26f, 0.24f, 0.4f, 0.24f); path.l(0.6f, 0.24f); path.q(0.74f, 0.24f, 0.82f, 0.5f)
                path.m(0.18f, 0.5f); path.q(0.26f, 0.76f, 0.4f, 0.76f); path.l(0.6f, 0.76f); path.q(0.74f, 0.76f, 0.82f, 0.5f)
                path.m(0.04f, 0.24f); path.q(0.12f, 0.24f, 0.18f, 0.5f)
                path.m(0.04f, 0.76f); path.q(0.12f, 0.76f, 0.18f, 0.5f)
                path.m(0.96f, 0.24f); path.q(0.88f, 0.24f, 0.82f, 0.5f)
                path.m(0.96f, 0.76f); path.q(0.88f, 0.76f, 0.82f, 0.5f)
                dot = Triple(0.5f, 0.5f, 0.05f)
            }
            MayhemApp.DUPLEX -> {
                // two arrows passing each other: sending and receiving at once
                path.m(0.10f, 0.34f); path.l(0.84f, 0.34f); path.m(0.70f, 0.20f); path.l(0.84f, 0.34f); path.l(0.70f, 0.48f)
                path.m(0.90f, 0.66f); path.l(0.16f, 0.66f); path.m(0.30f, 0.52f); path.l(0.16f, 0.66f); path.l(0.30f, 0.80f)
            }
            MayhemApp.DOPPLER -> {
                // echoes spreading from an antenna: the Doppler radar
                for ((c, r) in listOf(0.773f to 0.28f, 0.719f to 0.46f)) {
                    val half = Math.toDegrees(kotlin.math.asin(((if (r < 0.3f) 0.22f else 0.38f) / r).toDouble()))
                    var a = -90.0 - half; var first = true
                    while (a <= -90.0 + half + 1e-6) {
                        val x = 0.5f + r * cos(Math.toRadians(a)).toFloat(); val y = c + r * sin(Math.toRadians(a)).toFloat()
                        if (first) { path.m(x, y); first = false } else path.l(x, y)
                        a += 4.0
                    }
                    val e = -90.0 + half
                    path.l(0.5f + r * cos(Math.toRadians(e)).toFloat(), c + r * sin(Math.toRadians(e)).toFloat())
                }
                path.m(0.5f, 0.88f); path.l(0.5f, 0.68f)
                dot = Triple(0.5f, 0.88f, 0.05f)
            }
            MayhemApp.FQ -> {
                // a magnifier: FQ, the frequency directory (web glyphs.ts 'fq')
                circles.add(Triple(0.44f, 0.44f, 0.24f))
                path.m(0.61f, 0.61f); path.l(0.82f, 0.82f)
            }
            MayhemApp.CAPTURE -> {
                circles.add(Triple(0.5f, 0.5f, 0.36f))
                dot = Triple(0.5f, 0.5f, 0.2f)
            }
            MayhemApp.TRANSMIT -> {
                path.m(0.5f, 0.92f); path.l(0.5f, 0.5f)
                circles.add(Triple(0.5f, 0.5f, 0.08f))
                for (r in floatArrayOf(0.22f, 0.34f)) {
                    for (side in intArrayOf(-1, 1)) {
                        var a = 90.0 + side * 35.0; var first = true; val end = 90.0 + side * 78.0
                        while (if (side > 0) a <= end else a >= end) { val x = 0.5f + r * cos(Math.toRadians(a)).toFloat(); val y = 0.5f - r * sin(Math.toRadians(a)).toFloat(); if (first) { path.m(x, y); first = false } else path.l(x, y); a += side * 8.0 }
                    }
                }
                path.m(0.3f, 0.92f); path.l(0.7f, 0.92f)
            }
            MayhemApp.SIGGEN -> {
                // a sine turning into a square wave on a baseline: the signal generator (web glyphs.ts 'siggen')
                fun Path.c(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) { val a = p(x1, y1); val b = p(x2, y2); val o = p(x, y); cubicTo(a.x, a.y, b.x, b.y, o.x, o.y) }
                path.m(0.08f, 0.50f); path.c(0.16f, 0.18f, 0.26f, 0.18f, 0.34f, 0.50f); path.c(0.42f, 0.82f, 0.52f, 0.82f, 0.60f, 0.50f)
                path.m(0.60f, 0.50f); path.l(0.60f, 0.22f); path.l(0.74f, 0.22f); path.l(0.74f, 0.78f); path.l(0.88f, 0.78f); path.l(0.88f, 0.50f)
                path.m(0.08f, 0.90f); path.l(0.92f, 0.90f)
                dot = Triple(0.60f, 0.50f, 0.04f)
            }
            MayhemApp.TROLL -> {
                // A shopping cart — the Troll app's signature trick.
                path.m(0.1f, 0.22f); path.l(0.26f, 0.22f); path.l(0.36f, 0.64f); path.l(0.74f, 0.64f)
                path.m(0.26f, 0.34f); path.l(0.84f, 0.34f); path.l(0.74f, 0.64f)
                circles.add(Triple(0.42f, 0.8f, 0.06f))
                circles.add(Triple(0.7f, 0.8f, 0.06f))
            }
            MayhemApp.EVILCROW -> {
                // the twin CC1101s: two little radios side by side, each with its antenna and an emanation
                path.m(0.22f, 0.86f); path.l(0.78f, 0.86f)
                path.m(0.34f, 0.86f); path.l(0.34f, 0.46f)
                path.m(0.66f, 0.86f); path.l(0.66f, 0.46f)
                circles.add(Triple(0.34f, 0.40f, 0.055f))
                circles.add(Triple(0.66f, 0.40f, 0.055f))
                path.m(0.34f, 0.35f); path.q(0.2f, 0.26f, 0.24f, 0.12f)
                path.m(0.66f, 0.35f); path.q(0.8f, 0.26f, 0.76f, 0.12f)
            }
            MayhemApp.FLIPPER -> {
                // a handheld with its round D-pad on the right and a little screen on the left
                path.m(0.14f, 0.32f); path.l(0.86f, 0.32f); path.l(0.86f, 0.74f); path.l(0.14f, 0.74f); path.l(0.14f, 0.32f)
                path.m(0.22f, 0.42f); path.l(0.5f, 0.42f); path.l(0.5f, 0.62f); path.l(0.22f, 0.62f); path.l(0.22f, 0.42f)
                circles.add(Triple(0.69f, 0.53f, 0.1f))
                circles.add(Triple(0.69f, 0.53f, 0.035f))
            }
            MayhemApp.SETTINGS -> {
                circles.add(Triple(0.5f, 0.5f, 0.16f))
                for (k in 0 until 8) {
                    val a = Math.toRadians(k * 45.0)
                    val c = cos(a).toFloat(); val sn = sin(a).toFloat()
                    path.m(0.5f + 0.28f * c, 0.5f + 0.28f * sn); path.l(0.5f + 0.4f * c, 0.5f + 0.4f * sn)
                }
                circles.add(Triple(0.5f, 0.5f, 0.28f))
            }
        }
        val width = s * 0.07f
        drawPath(path, tint, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
        for ((cx, cy, r) in circles) drawCircle(tint, r * s, p(cx, cy), style = Stroke(width))
        val dd = dot
        if (dd != null) drawCircle(tint, dd.third * s + width * 0.3f, p(dd.first, dd.second))
    }
}
