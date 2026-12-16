package com.rocketgod.mayhem.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import com.rocketgod.mayhem.core.liveeye.EyeSnap
import com.rocketgod.mayhem.core.liveeye.EyeState
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/*
 * Drawing Live Eye: the eye (two symbols of every trace laid over each other, each its own stroke, the older ones
 * dimmer, as an oscilloscope's persistence fades) and the I×Q view beside it (the carrier's samples, older ones
 * dimmer, each symbol's middle brighter). The eye follows the Analyzer's (AnalyzerPaint's eye view): the cut dashed,
 * the two symbol edges ticked at a quarter and three quarters across, the sample point between them. The captions wrap
 * to the view's width. The I/Q points come unrounded and scaled to the largest, so a weak signal keeps its shape.
 * Twin of web/src/liveeye-paint.ts and the Apple App/ui/LiveEyePaint.swift.
 */

/** The theme's colors the two views draw with ([accent] is the app's). */
class EyeColors(val ink: Color, val accent: Color, val accent2: Color, val muted: Color, val paper: Color, val ok: Color)

/** Where the traces' values (lowest level 0, highest 1) are drawn: FSK with room either side, OOK and ASK from a little under nothing. */
fun eyeRange(fm: Boolean): Pair<Double, Double> = if (fm) -0.3 to 1.3 else -0.1 to 1.3

/**
 * A caption across the top of a view, [parts] joined with dots and wrapped onto as many lines as the width needs (a
 * narrow phone gets two or three short lines rather than one cut off). Returns the height it took.
 */
private fun DrawScope.caption(tm: TextMeasurer, parts: List<String>, c: Color, paper: Color): Float {
    val dpr = density
    val style = TextStyle(color = c, fontFamily = Mono, fontSize = (10 * dpr).toSp())
    val maxW = size.width - 12 * dpr
    val lines = ArrayList<String>()
    var cur = ""
    for (p in parts) {
        val next = if (cur.isEmpty()) p else "$cur · $p"
        if (cur.isEmpty() || tm.measure(next, style, softWrap = false, maxLines = 1).size.width <= maxW) cur = next
        else { lines.add(cur); cur = p }
    }
    if (cur.isNotEmpty()) lines.add(cur)
    // a part wider than the view on its own wraps too, so each line takes the height it needs
    val lh = 13 * dpr
    val hs = lines.map { l -> maxOf(lh, tm.measure(l, style, constraints = Constraints(maxWidth = max(1, maxW.toInt()))).size.height.toFloat()) }
    val h = 4 * dpr + hs.sum()
    drawRect(paper, Offset.Zero, Size(size.width, h))
    var y = 4 * dpr
    lines.forEachIndexed { k, l -> label(tm, l, 6 * dpr, y, c); y += hs[k] }
    return h
}

/** Small mono text at [x], [y], wrapped at the right edge rather than cut. */
private fun DrawScope.label(tm: TextMeasurer, text: String, x: Float, y: Float, c: Color, center: Boolean = false) {
    val style = TextStyle(color = c, fontFamily = Mono, fontSize = (10 * density).toSp())
    val maxW = max(1, (size.width - (if (center) 0f else x)).toInt())
    val r = tm.measure(text, style, constraints = Constraints(maxWidth = maxW))
    drawText(r, topLeft = Offset(if (center) x - r.size.width / 2f else x, y))
}

private fun eyeRateText(v: Double) = if (v >= 1000) String.format(Locale.US, "%.2fk", v / 1000) else String.format(Locale.US, "%.0f", v)

/** The eye. [trail] is how many of the newest traces to draw. */
fun DrawScope.paintLiveEye(tm: TextMeasurer, s: EyeSnap?, trail: Int, k: EyeColors) {
    val dpr = density
    val W = size.width; val H = size.height
    drawRect(k.paper)
    val m = if (s != null && s.count > 0) max(1, min(trail, s.count)) else 0
    val parts = if (s != null && s.count > 0)
        listOf("EYE", "$m traces", "${eyeRateText(s.symRate)} symbols a second", "ticks at the symbol edges", "the sample point between them")
    else listOf("EYE")
    val top = caption(tm, parts, k.muted, k.paper) + 2 * dpr; val h = H - top - 6 * dpr
    // the symbol edges at a quarter and three quarters across, the sample point between them
    for (x in floatArrayOf(W / 4, 3 * W / 4)) drawLine(k.ok.copy(alpha = 0.6f), Offset(x, top), Offset(x, top + h), 1f)
    if (s == null || s.count == 0) {
        label(tm, if (s != null && s.state != EyeState.SEARCHING) "waiting for the signal" else "no clock yet", W / 2, top + h / 2 - 6 * dpr, k.muted, center = true)
        return
    }
    val fm = s.mod == "FSK" || s.mod == "4FSK"
    val (lo, hi) = eyeRange(fm)
    fun yOf(v: Double) = (top + h - (max(lo, min(hi, v)) - lo) / (hi - lo) * h).toFloat()
    // the levels, faint
    for (v in s.levels) drawLine(k.muted.copy(alpha = 0.35f), Offset(0f, yOf(v)), Offset(W, yOf(v)), 1f)
    // the traces, oldest first: each its own stroke, so where they overlap the eye fills in, and older ones fade out
    val P = s.points; val first = s.count - m
    val lw = max(1f, dpr)
    val stroke = Stroke(lw, join = StrokeJoin.Round)
    fun trace(t: Int): Path {
        val p = Path()
        for (q in 0 until P) { val x = q.toFloat() / (P - 1) * W; val y = yOf(s.traces[t * P + q].toDouble()); if (q > 0) p.lineTo(x, y) else p.moveTo(x, y) }
        return p
    }
    for (t in first until s.count) {
        val age = (t - first + 1).toFloat() / m
        drawPath(trace(t), k.accent.copy(alpha = 0.05f + 0.6f * age * age), style = stroke)
    }
    // the newest, brightest, while the clock is locked (paused or searching, the newest is no fresher than the rest)
    if (s.state == EyeState.LOCKED) drawPath(trace(s.count - 1), k.ink.copy(alpha = 0.9f * k.ink.alpha), style = stroke)
    // the cut(s)
    val dash = PathEffect.dashPathEffect(floatArrayOf(6 * dpr, 4 * dpr))
    for (c in s.cuts) drawLine(k.accent2, Offset(0f, yOf(c)), Offset(W, yOf(c)), lw, pathEffect = dash)
    caption(tm, parts, k.muted, k.paper)
}

/** The I×Q view: the carrier's samples and each symbol's middle, scaled to the largest, older ones dimmer. */
fun DrawScope.paintLiveIq(tm: TextMeasurer, s: EyeSnap?, k: EyeColors) {
    val dpr = density
    val W = size.width; val H = size.height
    drawRect(k.paper)
    val parts = if (s != null && (s.iqCount > 0 || s.symCount > 0)) listOf("I×Q", "${s.iqCount} samples", "bright, each symbol's middle") else listOf("I×Q")
    val top = caption(tm, parts, k.muted, k.paper) + 2 * dpr; val h = H - top - 6 * dpr
    val side = min(W - 8 * dpr, h); val cx = W / 2; val cy = top + h / 2; val r = side / 2
    val axis = k.muted.copy(alpha = 0.4f)
    drawLine(axis, Offset(cx - r, cy), Offset(cx + r, cy), 1f)
    drawLine(axis, Offset(cx, cy - r), Offset(cx, cy + r), 1f)
    drawRect(axis, Offset(cx - r, cy - r), Size(side, side), style = Stroke(1f))
    if (s == null) return
    val dot = max(1f, dpr); val big = max(2f, 2 * dpr)
    fun pts(a: FloatArray, n: Int, col: Color, a0: Float, a1: Float, sz: Float) {
        // drawn in eight steps of age, oldest first, so the newest sit on top
        for (b in 0 until 8) {
            val i0 = floor(b * n / 8.0).toInt(); val i1 = floor((b + 1) * n / 8.0).toInt()
            if (i1 <= i0) continue
            val list = ArrayList<Offset>(i1 - i0)
            for (i in i0 until i1) list.add(Offset(cx + a[2 * i] * r, cy - a[2 * i + 1] * r))
            drawPoints(list, PointMode.Points, col.copy(alpha = a0 + (a1 - a0) * (b + 1) / 8), strokeWidth = sz, cap = StrokeCap.Square)
        }
    }
    pts(s.iq, s.iqCount, k.accent, 0.04f, 0.4f, dot)
    pts(s.sym, s.symCount, k.accent2, 0.1f, 0.9f, big)
}
