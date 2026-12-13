package com.rocketgod.mayhem.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeRect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Foldables (Galaxy Fold, Pixel Fold, through Jetpack WindowManager), the same behavior as the iPhone Duo build: the
// fold is read for this window (a folding feature, counted only while half open), a pane never sits on it, and the
// hinge only drives visuals, never a control. Everything is a no-op on a device without a fold, so phone and tablet
// layouts stay as they were.

/** How the window sits on a fold: flat (no fold, or fully open), half open like a book (the fold runs top to bottom),
 *  or half open on a table like a laptop (the fold runs side to side). */
enum class FoldPose { FLAT, BOOK, TABLETOP }

/** The fold inside one composable, in its own pixel space, widened to the room it keeps clear. */
@Immutable
data class FoldCrease(val rect: Rect, val vertical: Boolean) {
    val pose: FoldPose get() = if (vertical) FoldPose.BOOK else FoldPose.TABLETOP
}

/** The fold as WindowManager reports it for this window: its bounds in window pixels, which way it runs, half open. */
@Immutable
data class FoldWindow(val bounds: Rect? = null, val vertical: Boolean = false, val halfOpen: Boolean = false) {
    val pose: FoldPose get() = if (!halfOpen || bounds == null) FoldPose.FLAT else if (vertical) FoldPose.BOOK else FoldPose.TABLETOP
}

/** The hinge: seen on this device at all, the fold now, and how far open (180 flat, from the hinge sensor where there
 *  is one). Only visuals read the angle. */
object FoldState {
    var hinged by mutableStateOf(false)
    var window by mutableStateOf(FoldWindow())
    var angle by mutableFloatStateOf(180f)
}

object Fold {
    /** The least room kept clear across the fold. */
    private val clear = 12.dp

    /** The active fold inside a composable at [origin] (window pixels) and [size], or null: flat, fully open, no fold,
     *  or a fold too close to an edge to leave a usable pane on each side. */
    fun local(w: FoldWindow, origin: Offset, size: IntSize, density: Density): FoldCrease? {
        val b = w.bounds ?: return null
        if (w.pose == FoldPose.FLAT || size.width <= 0 || size.height <= 0 || origin == Offset.Unspecified) return null
        val f = b.translate(-origin.x, -origin.y)
        val sw = size.width.toFloat(); val sh = size.height.toFloat()
        with(density) {
            val minClear = clear.toPx()
            if (w.vertical) {
                if (f.top > sh * 0.25f || f.bottom < sh * 0.75f) return null
                val lo = max(0f, f.left); val hi = min(sw, f.right)
                val mid = (lo + hi) / 2f; val half = max(hi - lo, minClear) / 2f
                val r = Rect(max(0f, mid - half), 0f, min(sw, mid + half), sh)
                return if (r.left >= 120.dp.toPx() && sw - r.right >= 120.dp.toPx()) FoldCrease(r, true) else null
            }
            if (f.left > sw * 0.25f || f.right < sw * 0.75f) return null
            val lo = max(0f, f.top); val hi = min(sh, f.bottom)
            val mid = (lo + hi) / 2f; val half = max(hi - lo, minClear) / 2f
            val r = Rect(0f, max(0f, mid - half), sw, min(sh, mid + half))
            return if (r.top >= 100.dp.toPx() && sh - r.bottom >= 100.dp.toPx()) FoldCrease(r, false) else null
        }
    }
}

/** Where a composable sits in the window, so it can find the fold across it. Put [modifier] on it and read [crease]. */
@Stable
class FoldProbe {
    var origin by mutableStateOf(Offset.Unspecified)
    var size by mutableStateOf(IntSize.Zero)
    val modifier: Modifier = Modifier.onGloballyPositioned { origin = it.positionInWindow(); size = it.size }
}

@Composable
fun rememberFoldProbe(): FoldProbe = remember { FoldProbe() }

/** The active fold across the probed composable, in its own pixels, or null. */
@Composable
fun FoldProbe.crease(): FoldCrease? = Fold.local(FoldState.window, origin, size, LocalDensity.current)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** At the root: follows the window's fold (WindowManager) and, while half open, the hinge angle (visuals only). */
@Composable
fun FoldWatch() {
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() } ?: return
    LaunchedEffect(activity) {
        // remembered once seen, so the very first frame on a foldable already uses the fold-aware layout tree
        val prefs = activity.getSharedPreferences("fold", Context.MODE_PRIVATE)
        if (prefs.getBoolean("hinged", false)) FoldState.hinged = true
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
            val f = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
            if (f != null && !FoldState.hinged) {
                FoldState.hinged = true
                prefs.edit().putBoolean("hinged", true).apply()
            }
            FoldState.window = if (f == null) FoldWindow()
                else FoldWindow(f.bounds.toComposeRect(), f.orientation == FoldingFeature.Orientation.VERTICAL, f.state == FoldingFeature.State.HALF_OPENED)
        }
    }
    val half = FoldState.window.halfOpen
    DisposableEffect(activity, half) {
        val sm = activity.getSystemService(SensorManager::class.java)
        val sensor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) sm?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) else null
        if (!half || sm == null || sensor == null) {
            // no hinge sensor: half open reads as a right angle-ish fold, flat as flat
            FoldState.angle = if (half) 120f else 180f
            onDispose { }
        } else {
            val l = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) { if (e.values.isNotEmpty()) FoldState.angle = e.values[0] }
                override fun onAccuracyChanged(s: Sensor?, a: Int) {}
            }
            sm.registerListener(l, sensor, SensorManager.SENSOR_DELAY_UI)
            onDispose { sm.unregisterListener(l) }
        }
    }
}

/** A bar that must stay off a book-pose fold keeps to one side of it: [start] before the fold, else after it. A bar
 *  with a margin of its own ([inner]) comes that much closer, so its face keeps the same distance from the fold as
 *  the book pose's halves (no less than the fold's own half width). Flat screens, the tabletop pose and devices without
 *  a fold: unchanged. */
fun Modifier.foldSide(start: Boolean, inner: Dp = 0.dp): Modifier = composed {
    val probe = rememberFoldProbe()
    val c = probe.crease()?.takeIf { it.vertical }
    val density = LocalDensity.current
    val cut = with(density) { c?.let { max(it.rect.width / 2f - inner.toPx(), 0f) } ?: 0f }
    val endPad by animateDpAsState(if (start && c != null) with(density) { (probe.size.width - (c.rect.center.x - cut)).coerceAtLeast(0f).toDp() } else 0.dp, tween(350), label = "foldEnd")
    val startPad by animateDpAsState(if (!start && c != null) with(density) { (c.rect.center.x + cut).toDp() } else 0.dp, tween(350), label = "foldStart")
    this.then(probe.modifier).padding(start = startPad, end = endPad)
}

/** The shade along the fold: deeper as the device folds further, gone when it lies flat. Visual only, never touched. */
@Composable
fun FoldGutter(vertical: Boolean, modifier: Modifier = Modifier) {
    val target = if (FoldState.window.halfOpen) ((180f - FoldState.angle) / 90f).coerceIn(0f, 1f) else 0f
    val depth by animateFloatAsState(target, tween(350), label = "foldShade")
    val stops = listOf(Color.Transparent, Color.Black.copy(alpha = 0.45f * depth), Color.Transparent)
    Box(modifier.background(if (vertical) Brush.horizontalGradient(stops) else Brush.verticalGradient(stops)))
}

/**
 * The book pose's frame, set by the scaffold: where the top bar ends and where the app strip starts (window pixels),
 * the room kept under the bar, and the margin each half keeps from the fold (the same as from the outer edges). The
 * top bar sits over the half before the fold and the app strip under the half after it, so [FoldPanes] starts the first
 * half under the bar and runs it to the bottom, and starts the second half at the top and stops it over the strip: two
 * halves with the same top and bottom edges.
 */
@Immutable
data class BookChrome(val barBottom: Float, val stripTop: Float, val gap: Dp, val edge: Dp)

/** The book pose's frame for the panes under the scaffold, or null (not in book pose, or already taken by a pane). */
val LocalBookChrome = compositionLocalOf<BookChrome?> { null }

/** How many [FoldPanes] are laying out the book pose's two halves now. With none (an app that does not split), the
 *  scaffold keeps the app clear of the bar and the strip itself. */
object BookPanes { var count by mutableIntStateOf(0) }

/**
 * Two panes and, when folded, the fold between them. Flat: side by side, the first [lead] times as wide as the second
 * (the wide layout as it always was). Book: the first before the fold, the second after it. Tabletop: the first over
 * the fold (seen from a distance: the waterfall), the second under it (in reach: the controls). One layout for all
 * three, so the panes keep their state and slide from pose to pose instead of rebuilding.
 */
@Composable
fun FoldPanes(spacing: Dp, modifier: Modifier = Modifier, lead: Float = 1.35f, first: @Composable () -> Unit, second: @Composable () -> Unit) {
    val probe = rememberFoldProbe()
    val c = probe.crease()
    val sw = probe.size.width.toFloat().coerceAtLeast(1f)
    val sh = probe.size.height.toFloat().coerceAtLeast(1f)
    val density = LocalDensity.current
    val gap = with(density) { spacing.toPx() }
    // book pose under the scaffold: this layout takes the two halves, so the scaffold leaves the app the full height
    val chrome = LocalBookChrome.current
    val owns = chrome != null
    DisposableEffect(owns) { if (owns) BookPanes.count++; onDispose { if (owns) BookPanes.count-- } }
    val book = if (chrome != null && c?.vertical == true && probe.origin != Offset.Unspecified) with(density) {
        val y0 = probe.origin.y
        BookCut(top = ((chrome.barBottom + chrome.gap.toPx() - y0) / sh).coerceIn(0f, 0.5f),
            bottom = ((y0 + sh - chrome.stripTop) / sh).coerceIn(0f, 0.5f), edge = chrome.edge.toPx())
    } else null
    // the three frames as fractions of the whole, so they animate whatever the size; until this box has been measured
    // the frames are a guess, so they jump to the first real ones and only slide from pose to pose after that (a pane
    // sliding open from nothing squeezed the waterfall to a sliver on launch)
    val ready = probe.size.width > 0 && probe.size.height > 0
    val (a0, b0, g0) = paneFrames(c, sw, sh, if (ready) gap else 0f, lead, book)
    val a = paneFrame(a0, ready)
    val b = paneFrame(b0, ready)
    val g = paneFrame(g0, ready)
    Layout(
        content = {
            Box { CompositionLocalProvider(LocalBookChrome provides null) { first() } }
            Box { CompositionLocalProvider(LocalBookChrome provides null) { second() } }
            FoldGutter(c?.vertical ?: true)
        },
        modifier = modifier.then(probe.modifier)
    ) { ms, cs ->
        val w = cs.maxWidth; val h = cs.maxHeight
        fun px(r: Rect) = Rect(r.left * w, r.top * h, r.right * w, r.bottom * h)
        val rs = listOf(px(a), px(b), px(g))
        val ps = ms.mapIndexed { i, m ->
            val r = rs[min(i, 2)]
            m.measure(Constraints.fixed(r.width.roundToInt().coerceAtLeast(0), r.height.roundToInt().coerceAtLeast(0)))
        }
        layout(w, h) { ps.forEachIndexed { i, p -> val r = rs[min(i, 2)]; p.place(r.left.roundToInt(), r.top.roundToInt()) } }
    }
}

/** One pane's frame: [target] as is until the box is measured, then slid to each new target. */
@Composable
private fun paneFrame(target: Rect, ready: Boolean): Rect {
    val anim = remember { Animatable(target, Rect.VectorConverter) }
    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(target, ready) {
        if (!ready) return@LaunchedEffect
        if (!settled) { anim.snapTo(target); settled = true } else anim.animateTo(target, tween(350))
    }
    return if (settled) anim.value else target
}

/** The book pose's cut of a [FoldPanes] box: the first half's top and the second half's bottom (fractions of the
 *  height) and the margin each half keeps from the fold (pixels). */
private class BookCut(val top: Float, val bottom: Float, val edge: Float)

/** The first pane, the second and the fold between them, as fractions of a [sw] x [sh] box. */
private fun paneFrames(c: FoldCrease?, sw: Float, sh: Float, gap: Float, lead: Float, book: BookCut? = null): Triple<Rect, Rect, Rect> {
    if (c == null) {
        val w = max(0f, sw - gap)
        val a = (w * lead / (lead + 1f))
        return Triple(Rect(0f, 0f, a / sw, 1f), Rect((a + gap) / sw, 0f, 1f, 1f), Rect(a / sw, 0f, a / sw, 1f))
    }
    if (c.vertical) {
        if (book != null) {
            // two halves, each its side of the fold, kept the same margin from the fold as from the outer edge (or the
            // fold's own half width, when that is wider): the first under the top bar down to the bottom, the second
            // from the top down to the app strip
            val half = max(c.rect.width / 2f, book.edge)
            val l = ((c.rect.center.x - half) / sw).coerceAtLeast(0f); val r = ((c.rect.center.x + half) / sw).coerceAtMost(1f)
            return Triple(Rect(0f, book.top, l, 1f), Rect(r, 0f, 1f, 1f - book.bottom), Rect(l, 0f, r, 1f))
        }
        val half = max(c.rect.width, gap) / 2f
        val l = (c.rect.center.x - half) / sw; val r = (c.rect.center.x + half) / sw
        return Triple(Rect(0f, 0f, l, 1f), Rect(r, 0f, 1f, 1f), Rect(l, 0f, r, 1f))
    }
    val half = max(c.rect.height, gap) / 2f
    val t = (c.rect.center.y - half) / sh; val bt = (c.rect.center.y + half) / sh
    return Triple(Rect(0f, 0f, 1f, t), Rect(0f, bt, 1f, 1f), Rect(0f, t, 1f, bt))
}
