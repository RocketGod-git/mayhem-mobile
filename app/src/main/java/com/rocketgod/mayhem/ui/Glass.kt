package com.rocketgod.mayhem.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rocketgod.mayhem.core.MayhemApp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/**
 * Layered Glass, the default look (Skin.GLASS), the same tokens as the web app's `:root.glass` (styles.css).
 *
 * Three planes, each visibly above the last: the ground (near-black navy with two soft color fields drifting slowly),
 * panes (top bar, radio line, app bar, sheets, Settings) and raised controls on them (cards, chips, buttons) with
 * their own highlight and shadow. Compose has no backdrop blur, so the panes are translucent fills over the ground
 * instead: nothing here blurs, nothing costs a frame. The waterfall and the other canvases keep their own drawing
 * (the skin keeps Mayhem Mobile's paper, line, ink, muted and accents exactly).
 */
object Glass {
    val ground = Color(0xFF070A12)
    val fieldA = Color(70, 110, 255).copy(alpha = 0.22f)
    val fieldB = Color(150, 80, 255).copy(alpha = 0.16f)
    // panes
    val pane = Color(22, 30, 46).copy(alpha = 0.80f)
    val paneSolid = Color(0xFF121A29)
    val paneDeep = Color(14, 20, 32).copy(alpha = 0.96f)
    val line = Color(160, 190, 255).copy(alpha = 0.14f)
    val lineHi = Color(160, 190, 255).copy(alpha = 0.26f)
    val highlight = Color.White.copy(alpha = 0.10f)
    // raised controls
    val raiseTop = Color(40, 52, 78).copy(alpha = 0.92f)
    val raiseBottom = Color(18, 24, 38).copy(alpha = 0.95f)
    val ctl = Color(28, 38, 58).copy(alpha = 0.86f)
    val ctlLine = Color(160, 190, 255).copy(alpha = 0.17f)
    // recessed wells: segment bars, fields, switches
    val well = Color(4, 7, 13).copy(alpha = 0.58f)
    // the lit state's dark text
    val litInk = Color(0xFF06101F)
    // text on raised surfaces, a step brighter than the canvases' muted so it keeps 4.5:1 on the lightest card
    val inkHi = Color(0xFFF2F5FB)
    val mutedHi = Color(0xFFA9B5CA)
    // radii
    val rCtl = 12.dp
    val rChip = 16.dp
    val rCard = 18.dp
    val rPane = 20.dp

    /** Muted text: the brighter step under Layered Glass, the skin's own muted otherwise. */
    val muted: Color get() = if (Palette.glass) mutedHi else Palette.muted
    /** Strong text: the brighter step under Layered Glass. */
    val ink: Color get() = if (Palette.glass) inkHi else Palette.ink
}

/** The eight app families: each lights its apps' orbs, bar keys and glow under Layered Glass, so families read at a
 *  glance. Transmit wears public safety's red, Analyze and Tools share tools gray-blue (web main.ts FAMILY). */
enum class Family(val color: Color) {
    VOICE(Color(0xFF4C9DFF)), BCAST(Color(0xFFB28CFF)), SAFETY(Color(0xFFFF6B5E)), AIR(Color(0xFFFFB547)),
    HAM(Color(0xFF3DDC84)), SEA(Color(0xFF2FD4C8)), IOT(Color(0xFFFF7AC6)), TOOL(Color(0xFF8FA3C7)),
    UTIL(Color(0xFF8FA3C7)), TX(Color(0xFFFF6B5E));
}

fun familyOf(app: MayhemApp): Family = when (app) {
    MayhemApp.AUDIO, MayhemApp.CB, MayhemApp.GMRS, MayhemApp.PROWL -> Family.VOICE
    MayhemApp.HD, MayhemApp.ATSC, MayhemApp.CELL -> Family.BCAST
    MayhemApp.FLEET, MayhemApp.PAGER, MayhemApp.TRAINS, MayhemApp.MILITARY -> Family.SAFETY
    MayhemApp.ADSB, MayhemApp.AIRBAND, MayhemApp.UAT, MayhemApp.ACARS, MayhemApp.VDL2, MayhemApp.HFDL -> Family.AIR
    MayhemApp.HAM, MayhemApp.HAMPLUS, MayhemApp.APRS, MayhemApp.JS8, MayhemApp.LORA -> Family.HAM
    MayhemApp.AIS, MayhemApp.SAT, MayhemApp.SATCOM, MayhemApp.SONDES -> Family.SEA
    MayhemApp.DEVICES, MayhemApp.ERT, MayhemApp.BTLE, MayhemApp.WLAN -> Family.IOT
    MayhemApp.SPECTRUM, MayhemApp.ANALYZER, MayhemApp.LIVE_EYE, MayhemApp.LOOKING_GLASS, MayhemApp.SEARCH -> Family.TOOL
    MayhemApp.CAPTURE, MayhemApp.SETTINGS -> Family.UTIL
    MayhemApp.TRANSMIT, MayhemApp.TROLL -> Family.TX
}

/** A color a step toward white, for the top of a lit gradient. */
internal fun Color.lifted(k: Float = 0.36f): Color = lerp(this, Color.White, k)
/** A color a step toward black, for the bottom of an orb. */
internal fun Color.sunk(k: Float = 0.48f): Color = lerp(this, Color.Black, k)

/**
 * The ground: navy with two soft color fields (blue top-left, violet bottom-right) drifting a few percent over 40 s.
 * It sits on its own layer and moves four times a second, which is far below what the eye could see as steps on a
 * gradient this soft, so it never asks for a frame the waterfall needs. Frozen when the phone's animations are off.
 */
@Composable
fun GlassGround(modifier: Modifier = Modifier) {
    var t by remember { mutableFloatStateOf(0f) }
    val still = Motion.reduced
    LaunchedEffect(still) {
        if (still) { t = 0f; return@LaunchedEffect }
        val start = System.nanoTime()
        while (true) { delay(250); t = ((System.nanoTime() - start) / 1e9f) }
    }
    Canvas(modifier.fillMaxSize().graphicsLayer { }) {
        // ease back and forth over 40 s each way, like the web's alternate ease-in-out
        val ph = (sin(t / 40f * PI.toFloat()) + 1f) / 2f
        val dx = size.width * 0.03f * ph; val dy = size.height * 0.02f * ph
        drawRect(Glass.ground)
        drawRect(Brush.radialGradient(listOf(Glass.fieldA, Color.Transparent),
            center = Offset(size.width * 0.15f + dx, size.height * 0.10f + dy), radius = size.width * 0.95f * (1f + 0.04f * ph)))
        drawRect(Brush.radialGradient(listOf(Glass.fieldB, Color.Transparent),
            center = Offset(size.width * 0.88f - dx, size.height * 0.72f + dy), radius = size.width * 0.85f * (1f + 0.03f * ph)))
    }
}

/** A pane: translucent glass over the ground, a hairline edge brighter along the top, and a long soft shadow. */
fun Modifier.glassPane(shape: Shape = RoundedCornerShape(Glass.rPane), fill: Color = Glass.pane, elevation: Dp = 14.dp): Modifier = this
    .shadow(elevation, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(shape)
    .background(fill, shape)
    .border(1.dp, Brush.verticalGradient(listOf(Glass.lineHi, Glass.line, Glass.line)), shape)

/** A raised card: the 160 degree gradient, a hairline with a top highlight, its own shadow. [edge] tints the edge
 *  (a state, a system's color); [glow] adds the edge color's glow under it. */
fun Modifier.raised(shape: Shape = RoundedCornerShape(16.dp), edge: Color? = null, glow: Boolean = false, elevation: Dp = 6.dp): Modifier = this
    .shadow(elevation, shape, clip = false, ambientColor = if (glow && edge != null) edge else Color.Black, spotColor = if (glow && edge != null) edge else Color.Black)
    .clip(shape)
    .background(Brush.linearGradient(listOf(Glass.raiseTop, Glass.raiseBottom)), shape)
    .border(1.dp, if (edge != null) Brush.verticalGradient(listOf(edge.copy(alpha = 0.85f), edge.copy(alpha = 0.55f)))
        else Brush.verticalGradient(listOf(Glass.lineHi, Glass.line)), shape)

/** A resting control (chip, toggle, small button): a translucent fill, a hairline, a small shadow. */
fun Modifier.glassCtl(shape: Shape = RoundedCornerShape(Glass.rChip), edge: Color? = null): Modifier = this
    .shadow(3.dp, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(shape)
    .background(Glass.ctl, shape)
    .border(1.dp, edge?.copy(alpha = 0.55f) ?: Glass.ctlLine, shape)

/** The lit state: the color lightened at the top, a white top highlight and a glow of the same color under it. */
fun Modifier.lit(tint: Color, shape: Shape = RoundedCornerShape(Glass.rChip), glow: Dp = 8.dp): Modifier = this
    .shadow(glow, shape, clip = false, ambientColor = tint, spotColor = tint)
    .clip(shape)
    .background(Brush.verticalGradient(listOf(tint.lifted(), tint)), shape)
    .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Transparent)), shape)

/** A recessed well: segment bars, fields, switches. */
fun Modifier.well(shape: Shape = RoundedCornerShape(14.dp)): Modifier = this
    .clip(shape)
    .background(Glass.well, shape)
    .border(1.dp, Color(160, 190, 255).copy(alpha = 0.09f), shape)

/**
 * Press physics: held, it sinks 1 dp and scales to .98; let go, it springs back over about 140 ms. With the phone's
 * animations off it brightens instead of moving. Only under Layered Glass; the flat skins keep their look. Pair it with
 * the same [source] the clickable uses.
 */
fun Modifier.pressPhysics(source: MutableInteractionSource, scale: Float = 0.98f): Modifier = composed {
    if (!Palette.glass) return@composed this
    val pressed by source.collectIsPressedAsState()
    val k by animateFloatAsState(if (pressed) 1f else 0f, tween(if (pressed) 60 else 140), label = "press")
    if (Motion.reduced) return@composed this
    this.graphicsLayer {
        val s = 1f - (1f - scale) * k
        scaleX = s; scaleY = s; translationY = 1.dp.toPx() * k
    }
}

/** A clickable with press physics (and no ripple under Layered Glass: the press is the feedback). [look] is the
 *  surface (control, panel, raised...): it goes inside the press, so the whole surface sinks, not only its content. */
fun Modifier.pressable(enabled: Boolean = true, scale: Float = 0.98f, look: Modifier = Modifier, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    // with the phone's animations off the press shows as the usual ripple (a color change) instead of a movement
    if (Palette.glass && !Motion.reduced) this.pressPhysics(src, scale).then(look).clickable(src, indication = null, enabled = enabled) { onClick() }
    else this.then(look).clickable(enabled = enabled) { onClick() }
}

/** An app's icon in a 44 dp orb lit from the top-left in its family color, with a colored under-glow. */
@Composable
fun IconOrb(tint: Color, size: Dp = 44.dp, dim: Boolean = false, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(size * 0.32f)
    val c = if (dim) Color(0xFF8D97AB) else tint
    Box(
        Modifier.size(size)
            .shadow(if (dim) 2.dp else 10.dp, shape, clip = false, ambientColor = c, spotColor = c)
            .clip(shape)
            .drawBehind {
                drawRect(Brush.radialGradient(listOf(lerp(c, Color.White, 0.12f), c.sunk(if (dim) 0.6f else 0.48f)),
                    center = Offset(this.size.width * 0.3f, this.size.height * 0.2f), radius = this.size.width * 1.2f))
            }
            .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.45f), Color.Transparent, Color.Black.copy(alpha = 0.18f))), shape),
        contentAlignment = Alignment.Center, content = content
    )
}
