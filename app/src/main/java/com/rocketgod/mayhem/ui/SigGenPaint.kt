package com.rocketgod.mayhem.ui

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.SigGen
import com.rocketgod.mayhem.core.SigParams
import com.rocketgod.mayhem.core.sigDefaultParams
import com.rocketgod.mayhem.core.sigPreviewSpan
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/*
 * Drawing the Signal Generator's stage, every frame, from the same engine (core/SigGen.kt) the transmitter plays:
 * the spectrum (a Hann window and a 1024 point FFT, smoothed, a glowing line over a filled gradient, a dashed amber
 * peak hold, the carrier's line and the span), a scrolling waterfall under it, the time trace (amplitude for keyed
 * waves, frequency for the rest, made by its own generator at a rate that shows about three cycles or sixteen
 * symbols), and the I×Q phasor on the right (the newest frames as glowing traces, older ones fading; hidden when
 * the stage is narrow). Also the knob scales and readouts, and each wave card's little shape.
 * Twin of the drawing half of web/src/siggen-ui.ts.
 */

private const val N = 1024
/** The trace's length, and the most it can hold. */
private const val TN = 640
private const val TMAX = 8192

private fun traceUnits(w: String): Double = when (w) {
    "ook", "fsk", "fskwide", "msk", "gfsk" -> 16.0
    "brute" -> 90.0
    "chirp" -> 1.5
    "burst", "gauss" -> 3.0
    "noise", "cw" -> 0.0
    else -> 3.0
}
private fun tracePer(p: SigParams): Double = if (p.wave == "brute") 1 / (p.rate * 1e-6 * 2) else if (p.rate != 0.0) p.rate else 1000.0

/** The rate the trace is made at: about three cycles of a tone, sixteen data symbols, one sweep. */
internal fun sigTraceFs(p: SigParams): Double {
    val units = traceUnits(p.wave)
    if (units == 0.0) return sigPreviewSpan(p)
    return min(4_000_000.0, max(max(2000.0, sigMinFs(p)), TN * tracePer(p) / units))
}
/** The lowest rate that holds this wave without folding: a few samples a turn at its highest frequency. */
private fun sigMinFs(p: SigParams): Double {
    val top = when (p.wave) {
        "msk" -> p.rate / 4
        "chirp" -> p.dev / 2
        "am", "cw", "ook", "brute", "gauss", "burst" -> 0.0
        else -> p.dev
    }
    return 8 * top
}
/** How many trace samples to make at [fs]: the window's units, never more than the buffer holds. */
internal fun sigTraceLen(p: SigParams, fs: Double): Int {
    val units = traceUnits(p.wave)
    return if (units != 0.0) max(64, min(TMAX, (units * fs / tracePer(p)).roundToLong().toInt())) else TN
}

/** The waves the trace and the card draw as amplitude; the rest as frequency. */
internal val SIG_AMP_WAVES = setOf("cw", "am", "ook", "brute", "gauss", "burst")

private fun f1(v: Double, places: Int) = String.format(Locale.US, "%.${places}f", v)
internal fun sigFmtHz(v: Double): String = when {
    v >= 1e6 -> "${f1(v / 1e6, if (v >= 1e7) 1 else 2)} MHz"
    v >= 1000 -> "${f1(v / 1000, if (v >= 1e5) 0 else if (v >= 1e4) 1 else 2)} kHz"
    else -> "${v.roundToLong()} Hz"
}
internal fun sigFmtVal(v: Double, unit: String): String = when (unit) {
    "Hz" -> sigFmtHz(v)
    "baud" -> if (v >= 1000) "${f1(v / 1000, if (v >= 1e4) 1 else 2)}k baud" else "${v.roundToLong()} baud"
    else -> "${if (v >= 1000) f1(v / 1000, 1) + "k" else v.roundToLong().toString()} $unit"
}
/** Sliders move on a log scale, so a knob that spans 10 Hz to 20 kHz has room at both ends. */
internal fun sigToPos(v: Double, min: Double, max: Double): Int = (1000 * ln(v / min) / ln(max / min)).roundToInt()
internal fun sigFromPos(p: Double, min: Double, max: Double): Double {
    val v = min * (max / min).pow(p / 1000)
    val mag = 10.0.pow(floor(log10(v)) - 1)
    return min(max, max(min, Math.round(v / mag) * mag))
}

/** One trace value: amplitude for keyed waves, frequency (over its full swing) for the rest, noise as its I. */
private fun traceValue(wave: String, re: FloatArray, im: FloatArray, i: Int, lastPh: DoubleArray, fs: Double, scale: Double, amp: Boolean): Double {
    if (wave == "noise") return re[i].toDouble()
    if (amp) return hypot(re[i].toDouble(), im[i].toDouble()) * 2 - 1
    val ph = atan2(im[i].toDouble(), re[i].toDouble())
    var d = ph - lastPh[0]
    if (d > PI) d -= 2 * PI
    if (d < -PI) d += 2 * PI
    lastPh[0] = ph
    return d * fs / (2 * PI) / scale
}

/** A wave's shape, drawn by the engine itself: amplitude for keyed waves, frequency for the rest, -1..1 at each point. */
internal fun sigGlyph(id: String): FloatArray {
    var p = sigDefaultParams(id)
    if (id == "brute") p = p.copy(rate = 100.0)
    val fs = sigTraceFs(p); val n = min(4000, sigTraceLen(p, fs))
    val g = SigGen(p, fs)
    val re = FloatArray(n); val im = FloatArray(n)
    g.fill(re, im, n)
    val amp = id in SIG_AMP_WAVES
    val scale = max(1.0, if (id == "msk") p.rate / 4 else if (id == "chirp") p.dev / 2 else if (p.dev != 0.0) p.dev else 1.0)
    val last = doubleArrayOf(atan2(im[0].toDouble(), re[0].toDouble()))
    val step = max(1, n / 128)
    val out = ArrayList<Float>()
    var i = 0
    // the points the card draws, every [step]th, x evenly across (the last x short of the edge, as the web's)
    val xs = ArrayList<Float>()
    for (k in 0 until n) {
        val v = traceValue(id, re, im, k, last, fs, scale, amp).coerceIn(-1.0, 1.0)
        if (k == i) { out.add(v.toFloat()); xs.add(k / (n - 1f)); i += step }
    }
    // packed as x, y pairs
    val r = FloatArray(out.size * 2)
    for (k in out.indices) { r[2 * k] = xs[k]; r[2 * k + 1] = out[k] }
    return r
}

/** The theme's colors the stage draws with ([accent] is the app's). */
class SigColors(val accent: Color, val accent2: Color, val danger: Color, val paper: Color, val ink: Color, val muted: Color)

/** The stage's working state: the preview and trace generators, the spectrum, its peak hold, the waterfall and the phasor's trail. */
class SigStage {
    private var prev: SigGen? = null
    private var prevFs = 0.0
    private var tGen: SigGen? = null
    private var tFs = 0.0
    private val re = FloatArray(N); private val im = FloatArray(N)
    private val fre = FloatArray(N); private val fim = FloatArray(N)
    private val spec = FloatArray(N); private val peak = FloatArray(N) { -120f }
    private val win = FloatArray(N) { i -> (0.5 - 0.5 * cos(2 * PI * i / (N - 1))).toFloat() }
    private val tre = FloatArray(TMAX); private val tim = FloatArray(TMAX); private var tn = TN
    private val trail = ArrayDeque<FloatArray>()
    private var wfBmp: Bitmap? = null
    private var wfImg: ImageBitmap? = null
    private var wfRow = IntArray(0)
    private var wfHead = 0
    private val path = Path()

    /** Paint one frame. [on]: keyed and on the air (the hot color turns red). */
    fun DrawScope.paint(tm: TextMeasurer, p: SigParams, freqHz: Long, on: Boolean, k: SigColors) {
        val dpr = density
        val hot = if (on) k.danger else k.accent
        val W = size.width; val H = size.height

        // the preview runs at a rate that fits the signal: its spectrum fills the plot
        val span = sigPreviewSpan(p)
        val pg = prev
        if (pg == null || prevFs != span) { prev = SigGen(p, span); prevFs = span; peak.fill(-120f) } else pg.set(p)
        prev!!.fill(re, im, N)
        for (i in 0 until N) { fre[i] = re[i] * win[i]; fim[i] = im[i] * win[i] }
        Dsp.fft(fre, fim)
        for (kk in 0 until N) {
            val j = (kk + N / 2) % N
            val db = (10 * log10((fre[j] * fre[j] + fim[j] * fim[j]).toDouble() / (N * N / 4.0) + 1e-12)).toFloat()
            spec[kk] = spec[kk] * 0.55f + db * 0.45f
            peak[kk] = max(spec[kk], peak[kk] - 0.35f)
        }

        val narrow = W < 520 * dpr
        val iqW = if (narrow) 0f else min(H * 0.9f, W * 0.3f).roundToInt().toFloat()
        val pw = (W - iqW - (if (iqW > 0) 10 * dpr else 0f)).roundToInt().toFloat()
        val specH = (H * 0.46f).roundToInt().toFloat(); val traceH = (H * 0.2f).roundToInt().toFloat()
        val wfH = max(1, (H - specH - traceH - 8 * dpr).roundToInt())

        // ground: the paper with a slow vignette, a faint grid
        drawRect(Brush.verticalGradient(0f to lerp(k.paper, hot, 0.10f), 0.5f to k.paper, 1f to lerp(k.paper, k.accent2, 0.05f), startY = 0f, endY = H))
        val grid = k.ink.copy(alpha = 0.07f)
        for (i in 1 until 10) { val x = (pw * i / 10).roundToInt() + 0.5f; drawLine(grid, Offset(x, 0f), Offset(x, specH), 1f) }
        for (i in 1 until 6) { val y = (specH * i / 6).roundToInt() + 0.5f; drawLine(grid, Offset(0f, y), Offset(pw, y), 1f) }

        // the spectrum: a filled glow, the live line, the slow peak hold
        val lo = -90f; val hi = 5f
        fun yOf(db: Float) = specH - ((db - lo) / (hi - lo)).coerceIn(0f, 1f) * (specH - 14 * dpr) - 2 * dpr
        path.reset(); path.moveTo(0f, specH)
        for (kk in 0 until N) path.lineTo(kk / (N - 1f) * pw, yOf(spec[kk]))
        path.lineTo(pw, specH); path.close()
        drawPath(path, Brush.verticalGradient(listOf(hot.copy(alpha = 0.70f), hot.copy(alpha = 0f)), startY = 0f, endY = specH))
        path.reset()
        for (kk in 0 until N) { val x = kk / (N - 1f) * pw; val y = yOf(spec[kk]); if (kk > 0) path.lineTo(x, y) else path.moveTo(x, y) }
        glowStroke(path, hot, 1.6f * dpr, 14f * dpr)
        path.reset()
        for (kk in 0 until N) { val x = kk / (N - 1f) * pw; val y = yOf(peak[kk]); if (kk > 0) path.lineTo(x, y) else path.moveTo(x, y) }
        drawPath(path, k.accent2.copy(alpha = 0.75f), style = Stroke(1f * dpr, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2 * dpr, 3 * dpr))))
        // the carrier's line and the span
        drawLine(k.ink.copy(alpha = 0.30f), Offset(pw / 2 + 0.5f, 0f), Offset(pw / 2 + 0.5f, specH), 1f)
        val small = TextStyle(color = k.muted, fontFamily = Mono, fontSize = (10 * dpr).toSp())
        text(tm, "−${sigFmtHz(span / 2)}", small, 4 * dpr, specH - 2 * dpr, 0f, 1f)
        text(tm, "+${sigFmtHz(span / 2)}", small, pw - 4 * dpr, specH - 2 * dpr, 1f, 1f)
        text(tm, "${f1(freqHz / 1e6, 4)} MHz", small, pw / 2, specH - 2 * dpr, 0.5f, 1f)

        // the waterfall: one new row a frame, the rest slides down (a ring of rows, the newest drawn on top)
        val wy = specH + 4 * dpr
        val ww = max(1, pw.roundToInt())
        var bmp = wfBmp
        if (bmp == null || bmp.width != ww || bmp.height != wfH) {
            bmp = Bitmap.createBitmap(ww, wfH, Bitmap.Config.ARGB_8888).also { it.eraseColor(toArgb(k.paper)) }
            wfBmp = bmp; wfImg = bmp.asImageBitmap(); wfRow = IntArray(ww); wfHead = 0
        }
        val hr = hot.red * 255; val hg = hot.green * 255; val hb = hot.blue * 255
        val ar = k.accent2.red * 255; val ag = k.accent2.green * 255; val ab = k.accent2.blue * 255
        val pr = k.paper.red * 255; val pgc = k.paper.green * 255; val pb = k.paper.blue * 255
        for (x in 0 until ww) {
            // the strongest bin under this pixel, so a narrow line is never stepped over
            val b0 = floor(x.toDouble() / ww * N).toInt(); val b1 = max(b0 + 1, floor((x + 1).toDouble() / ww * N).toInt())
            var db = -200f; var b = b0; while (b < b1 && b < N) { if (spec[b] > db) db = spec[b]; b++ }
            // paper, then the accent, then amber, then white at the very top: a quiet floor and lines that burn
            val t = ((db + 78) / 72).coerceIn(0f, 1f)
            val r: Float; val g: Float; val bl: Float
            if (t < 0.55f) { val u = t / 0.55f; r = pr + (hr - pr) * u; g = pgc + (hg - pgc) * u; bl = pb + (hb - pb) * u }
            else if (t < 0.85f) { val u = (t - 0.55f) / 0.3f; r = hr + (ar - hr) * u; g = hg + (ag - hg) * u; bl = hb + (ab - hb) * u }
            else { val u = (t - 0.85f) / 0.15f; r = ar + (255 - ar) * u; g = ag + (255 - ag) * u; bl = ab + (255 - ab) * u }
            wfRow[x] = (0xFF shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or bl.toInt().coerceIn(0, 255)
        }
        wfHead = (wfHead - 1 + wfH) % wfH
        bmp.setPixels(wfRow, 0, ww, 0, wfHead, ww, 1)
        val img = wfImg!!
        val topRows = wfH - wfHead
        drawImage(img, IntOffset(0, wfHead), IntSize(ww, topRows), IntOffset(0, wy.roundToInt()), IntSize(ww, topRows))
        if (wfHead > 0) drawImage(img, IntOffset(0, 0), IntSize(ww, wfHead), IntOffset(0, wy.roundToInt() + topRows), IntSize(ww, wfHead))

        // the time trace: amplitude for keyed waves, frequency for the rest, across the frame just made
        val ty = wy + wfH + 4 * dpr; val th = traceH - 4 * dpr
        drawRect(k.ink.copy(alpha = 0.04f), Offset(0f, ty), Size(pw, th))
        val amp = p.wave in SIG_AMP_WAVES
        val scale = if (p.wave == "msk") p.rate / 4 else if (p.wave == "chirp") p.dev / 2 else max(1.0, p.dev)
        val tfs = sigTraceFs(p)
        val tg = tGen
        if (tg == null || tFs != tfs) { tGen = SigGen(p, tfs); tFs = tfs } else tg.set(p)
        tn = sigTraceLen(p, tfs)
        tGen!!.fill(tre, tim, tn)
        val last = doubleArrayOf(atan2(tim[0].toDouble(), tre[0].toDouble()))
        path.reset()
        for (i in 0 until tn) {
            var v = traceValue(p.wave, tre, tim, i, last, tfs, scale, amp)
            if (!amp && p.wave != "noise" && i == 0) v = 0.0
            val x = i / (tn - 1f) * pw; val y = ty + th / 2 - v.coerceIn(-1.0, 1.0).toFloat() * (th / 2 - 3 * dpr)
            if (i > 0) path.lineTo(x, y) else path.moveTo(x, y)
        }
        glowStroke(path, k.accent2, 1.3f * dpr, 8f * dpr)
        text(tm, if (amp || p.wave == "noise") "AMPLITUDE" else "FREQUENCY", small, 4 * dpr, ty + 2 * dpr, 0f, 0f)

        // the I×Q phasor: the newest points glow brightest
        if (iqW > 0) {
            val x0 = pw + 10 * dpr
            val cx = x0 + iqW / 2; val cy = H / 2; val R = min(iqW, H) / 2 - 12 * dpr
            drawRect(k.ink.copy(alpha = 0.03f), Offset(x0, 0f), Size(iqW, H))
            val ring = k.ink.copy(alpha = 0.12f)
            drawCircle(ring, R, Offset(cx, cy), style = Stroke(1f))
            drawLine(ring, Offset(cx - R, cy), Offset(cx + R, cy), 1f)
            drawLine(ring, Offset(cx, cy - R), Offset(cx, cy + R), 1f)
            // the newest frames as glowing traces, older ones fading: a circle for FM, a line for AM, dots for keying
            val pn = min(tn, 1200)
            val pts = FloatArray(pn * 2)
            for (i in 0 until pn) { pts[2 * i] = tre[i]; pts[2 * i + 1] = tim[i] }
            trail.addLast(pts); if (trail.size > 6) trail.removeFirst()
            trail.forEachIndexed { kk, tr ->
                val age = (kk + 1f) / trail.size; val newest = kk == trail.size - 1
                val c = (if (newest) hot else k.accent2).copy(alpha = (10 + 70 * age * age) / 100f)
                path.reset()
                for (i in 0 until tr.size / 2) { val x = cx + tr[2 * i] * R; val y = cy - tr[2 * i + 1] * R; if (i > 0) path.lineTo(x, y) else path.moveTo(x, y) }
                if (newest) glowStroke(path, c, 1.8f * dpr, 12f * dpr, BlendMode.Plus)
                else drawPath(path, c, style = Stroke(1f * dpr, join = StrokeJoin.Round), blendMode = BlendMode.Plus)
            }
            val lastTr = trail.last(); val li = lastTr.size / 2 - 1
            if (li >= 0) {
                val dot = Offset(cx + lastTr[2 * li] * R, cy - lastTr[2 * li + 1] * R)
                for (s in 3 downTo 1) drawCircle(hot.copy(alpha = 0.10f * (4 - s)), 3.2f * dpr + s * 4f * dpr, dot)
                drawCircle(Color.White, 3.2f * dpr, dot)
            }
            text(tm, "I × Q", small, x0 + 6 * dpr, 6 * dpr, 0f, 0f)
        }
    }

    /** Let the waterfall's bitmap go (the screen closed). */
    fun release() { wfBmp?.recycle(); wfBmp = null; wfImg = null }

    /** A line with a soft halo, as a canvas shadow draws it: wide faint strokes under the line itself. */
    private fun DrawScope.glowStroke(path: Path, c: Color, width: Float, blur: Float, blend: BlendMode = BlendMode.SrcOver) {
        for ((w, a) in listOf(blur to 0.06f, blur * 0.6f to 0.10f, blur * 0.3f to 0.18f))
            drawPath(path, c.copy(alpha = c.alpha * a), style = Stroke(width + w, cap = StrokeCap.Round, join = StrokeJoin.Round), blendMode = blend)
        drawPath(path, c, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round), blendMode = blend)
    }

    /** Text placed by an anchor: [ax] 0 left, 0.5 center, 1 right of [x]; [ay] 0 top, 1 bottom at [y]. */
    private fun DrawScope.text(tm: TextMeasurer, s: String, style: TextStyle, x: Float, y: Float, ax: Float, ay: Float) {
        val r = tm.measure(s, style, softWrap = false, maxLines = 1)
        drawText(r, topLeft = Offset(x - r.size.width * ax, y - r.size.height * ay))
    }

    private fun toArgb(c: Color): Int = (0xFF shl 24) or ((c.red * 255).toInt() shl 16) or ((c.green * 255).toInt() shl 8) or (c.blue * 255).toInt()
}
