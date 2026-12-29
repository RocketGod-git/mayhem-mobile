package com.rocketgod.mayhem.desktop.ui

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
/**
 * The waterfall, ported from the app's `ui/Waterfall.kt`: the same Inferno colour map, the same max-pool/interpolating
 * resample, and the same ring of rows with the newest at [WaterfallHistory.head]. Only the storage differs — a desktop
 * has no `android.graphics.Bitmap`, so the history is one Compose [ImageBitmap] painted through its own [Canvas].
 */
object Waterfalls {
    /** 256 colours for 0..1 — [Waterfalls.lut] for [WfPalette.INFERNO], stop for stop. */
    val INFERNO: IntArray = ramp(
        listOf(
            0.00f to 0xFF000004.toInt(), 0.13f to 0xFF1F0C48.toInt(), 0.25f to 0xFF550F6D.toInt(),
            0.38f to 0xFF88226A.toInt(), 0.50f to 0xFFBA3655.toInt(), 0.63f to 0xFFE35933.toInt(),
            0.75f to 0xFFF98C0A.toInt(), 0.88f to 0xFFF9C932.toInt(), 1.00f to 0xFFFCFFA4.toInt(),
        ),
    )
}

/** Straight colour ramp through [stops] (position, ARGB), as the phone builds its waterfall palettes. */
private fun ramp(stops: List<Pair<Float, Int>>): IntArray = IntArray(256) { i ->
    val t = i / 255f
    var k = 0
    while (k < stops.size - 2 && t > stops[k + 1].first) k++
    val (t0, c0) = stops[k]; val (t1, c1) = stops[k + 1]
    val f = ((t - t0) / (t1 - t0)).coerceIn(0f, 1f)
    fun ch(c: Int, s: Int) = (c shr s) and 0xff
    val r = (ch(c0, 16) + (ch(c1, 16) - ch(c0, 16)) * f).roundToInt()
    val g = (ch(c0, 8) + (ch(c1, 8) - ch(c0, 8)) * f).roundToInt()
    val b = (ch(c0, 0) + (ch(c1, 0) - ch(c0, 0)) * f).roundToInt()
    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * Resample [bins] into [out], one value per column from bin [lo] with [span] bins per column: max-pooled when a column
 * covers more than one bin so a narrow carrier never falls between pixels, interpolated when it covers less.
 */
fun resample(bins: FloatArray, out: FloatArray, lo: Float, span: Float) {
    val n = out.size; val nb = bins.size
    if (nb == 0) return
    if (span >= 1f) for (x in 0 until n) {
        val a = floor(lo + x * span).toInt().coerceIn(0, nb - 1)
        val b = floor(lo + (x + 1) * span).toInt().coerceIn(a + 1, nb)
        var m = 0f
        for (i in a until b) if (bins[i] > m) m = bins[i]
        out[x] = m
    } else for (x in 0 until n) {
        val p = (lo + (x + 0.5f) * span - 0.5f).coerceIn(0f, (nb - 1).toFloat())
        val i = p.toInt(); val f = p - i
        out[x] = if (i + 1 < nb) bins[i] * (1 - f) + bins[i + 1] * f else bins[i]
    }
}

/**
 * The history ring: [rows] rows of [cols] pixels, newest row at [head] and older rows after it, wrapping. One row is
 * laid down per spectrum frame (four while the ring is still filling, the drop-in the phone does), and a peak hold is
 * kept per column, decaying as the phone's does.
 */
class WaterfallHistory(val cols: Int, val rows: Int) {
    /** The whole history, drawn in at most two slices (see the screen). */
    val bitmap: ImageBitmap = ImageBitmap(cols, rows)
    private val canvas: Canvas = Canvas(bitmap)
    private val paint = Paint()
    private val rowArgb = IntArray(cols)
    private val last = FloatArray(cols)
    val peak = FloatArray(cols)
    var head = 0
    var filled = 0
    /** The spectrum the newest row was made from, so a frame is laid down once. */
    var lastSpec: FloatArray? = null
    /** The span and centre the rows were laid against: the ring is keyed to them so no row is relabelled. */
    var lastSpan = 0
    var lastCenter = 0L

    /** The spectrum resampled to one value per column: what the trace is drawn from. */
    val trace: FloatArray get() = last

    val hasTrace: Boolean get() = lastSpec != null

    fun clear() {
        head = 0; filled = 0; peak.fill(0f); last.fill(0f); lastSpec = null
    }

    /**
     * Key the ring to [spanHz] and [centerHz]: a new span clears the history as the phone does, and a new centre
     * (LO) clears it too so old rows never sit under the wrong frequency. Returns whether it cleared.
     */
    fun key(spanHz: Int, centerHz: Long): Boolean {
        if (spanHz <= 0) return false
        val changed = (lastSpan != 0 && lastSpan != spanHz) || (lastCenter != 0L && lastCenter != centerHz)
        if (changed) clear()
        lastSpan = spanHz; lastCenter = centerHz
        return changed
    }

    /** Lay down [spec] (0..1 across the span, any length) as the newest row, keyed to [spanHz] and [centerHz]. */
    fun push(spec: FloatArray, spanHz: Int, centerHz: Long) {
        key(spanHz, centerHz)
        lastSpec = spec
        resample(spec, last, 0f, spec.size.toFloat() / cols)
        for (x in 0 until cols) {
            val v = last[x]
            rowArgb[x] = Waterfalls.INFERNO[(v * 255f).toInt().coerceIn(0, 255)]
            peak[x] = if (v > peak[x]) v else peak[x] * 0.985f
        }
        // one rect per stretch of equal colour: a quiet span is a handful of rects, not one per pixel
        repeat(if (filled < rows) 4 else 1) {
            head = (head - 1 + rows) % rows
            var x = 0
            while (x < cols) {
                val c = rowArgb[x]; var e = x + 1
                while (e < cols && rowArgb[e] == c) e++
                paint.color = Color(c)
                canvas.drawRect(x.toFloat(), head.toFloat(), e.toFloat(), head + 1f, paint)
                x = e
            }
            if (filled < rows) filled++
        }
    }

    /** The history rows read from [head] to the end of the ring; the rest follow from row 0 (see the screen). */
    fun firstSlice(): Int = min(min(filled, rows), rows - head)
}
