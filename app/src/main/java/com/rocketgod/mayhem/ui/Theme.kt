package com.rocketgod.mayhem.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import com.rocketgod.mayhem.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Skins. The six after "Mayhem Mobile" are the PortaPack Mayhem firmware's own themes (firmware/application/
 * theme.cpp): paper = bg_darkest, surface/panel = the next steps up, line = bg_dark, muted = fg_dark,
 * accent = fg_medium / table-header, accent2 = option_active. "Mayhem Mobile" is the default: the same
 * structure in a calmer blue-black, tuned for a phone OLED. "Cyan" is Wardrive Go's palette.
 */
enum class Skin(
    val title: String, val paper: Color, val surface: Color, val panel: Color, val line: Color,
    val ink: Color, val muted: Color, val accent: Color, val accent2: Color, val glass: Boolean = false
) {
    // Layered Glass, the default: Mayhem Mobile's paper, line, ink, muted and accents exactly (the waterfall and the
    // other canvases read those), with the surfaces lifted a step and the layered look switched on (see Glass).
    GLASS("Layered Glass", Color(0xFF0A0D13), Color(0xFF141C2B), Color(0xFF1C2638), Color(0xFF2A3348), Color(0xFFE8ECF4), Color(0xFF8D97AB), Color(0xFF4C8DFF), Color(0xFFFFAF00), glass = true),
    MAYHEM("Mayhem Mobile", Color(0xFF0A0D13), Color(0xFF121722), Color(0xFF1A2130), Color(0xFF2A3348), Color(0xFFE8ECF4), Color(0xFF8D97AB), Color(0xFF4C8DFF), Color(0xFFFFAF00)),
    CLASSIC("Mayhem Default", Color(0xFF000000), Color(0xFF141414), Color(0xFF1F1F1F), Color(0xFF3F3F3F), Color(0xFFFFFFFF), Color(0xFF7F7F7F), Color(0xFF3B6CFF), Color(0xFFFFD200)),
    YELLOW("Mayhem Yellow", Color(0xFF1F1F00), Color(0xFF2E2E00), Color(0xFF444400), Color(0xFF666600), Color(0xFFFFFFFF), Color(0xFF999900), Color(0xFFCCCC00), Color(0xFFFFAF00)),
    AQUA("Mayhem Aqua", Color(0xFF001F1F), Color(0xFF002E2E), Color(0xFF004444), Color(0xFF006666), Color(0xFFFFFFFF), Color(0xFF009999), Color(0xFF00CCCC), Color(0xFF0090C8)),
    GREEN("Mayhem Green", Color(0xFF002104), Color(0xFF003006), Color(0xFF004009), Color(0xFF004F09), Color(0xFFFFFFFF), Color(0xFF00630C), Color(0xFF00CD1E), Color(0xFFFFAF00)),
    RED("Mayhem Red", Color(0xFF210400), Color(0xFF300600), Color(0xFF400900), Color(0xFF4F0900), Color(0xFFFFFFFF), Color(0xFF8F1100), Color(0xFFCD1E00), Color(0xFFFFAF00)),
    DARK("Mayhem Dark", Color(0xFF000000), Color(0xFF0C0C0C), Color(0xFF161616), Color(0xFF303030), Color(0xFFFFFFFF), Color(0xFF808080), Color(0xFFC8C8C8), Color(0xFF606060)),
    WARBLE("Cyan", Color(0xFF06090A), Color(0xFF0E1618), Color(0xFF16211F), Color(0xFF2C3D3B), Color(0xFFE9F3F0), Color(0xFF94A9A4), Color(0xFF37ECCB), Color(0xFFFFD24A));
}

/** The live palette. State-backed so a skin change recomposes every screen. */
object Palette {
    var paper by mutableStateOf(Skin.GLASS.paper); private set
    var surface by mutableStateOf(Skin.GLASS.surface); private set
    var panel by mutableStateOf(Skin.GLASS.panel); private set
    var line by mutableStateOf(Skin.GLASS.line); private set
    var ink by mutableStateOf(Skin.GLASS.ink); private set
    var muted by mutableStateOf(Skin.GLASS.muted); private set
    var accent by mutableStateOf(Skin.GLASS.accent); private set
    var accent2 by mutableStateOf(Skin.GLASS.accent2); private set
    /** The layered look is on (Layered Glass): panes, raised controls, family colors and the two typefaces. */
    var glass by mutableStateOf(true); private set
    val danger = Color(0xFFFF5B52)
    val ok = Color(0xFF3DDC84)
    /** Peak-hold trace colour: the secondary accent unless it is too dark to read over the spectrum. */
    val hold: Color get() = if (accent2.luminance() < 0.15f) ink.copy(alpha = 0.6f) else accent2

    fun apply(s: Skin) {
        paper = s.paper; surface = s.surface; panel = s.panel; line = s.line
        ink = s.ink; muted = s.muted; accent = s.accent; accent2 = s.accent2; glass = s.glass
    }
}

/** Skin selection + persistence. */
object Skins {
    var current by mutableStateOf(Skin.GLASS); private set

    fun load(ctx: Context) {
        val prefs = ctx.getSharedPreferences("mayhem", Context.MODE_PRIVATE)
        var name = prefs.getString("skin", null)
        // Mayhem Mobile was the default, so a saved MAYHEM moves to Layered Glass once (as on the web). Picking Mayhem
        // Mobile again in Settings after that sticks.
        if (name == Skin.MAYHEM.name && !prefs.getBoolean("skinGlass", false)) name = Skin.GLASS.name
        if (!prefs.getBoolean("skinGlass", false)) prefs.edit().putBoolean("skinGlass", true).apply()
        Motion.load(ctx)
        set(ctx, runCatching { Skin.valueOf(name ?: "") }.getOrDefault(Skin.GLASS), persist = false)
    }

    fun set(ctx: Context, skin: Skin, persist: Boolean = true) {
        current = skin
        Palette.apply(skin)
        if (persist) ctx.getSharedPreferences("mayhem", Context.MODE_PRIVATE).edit().putString("skin", skin.name).apply()
    }
}

/** The instrument voice: JetBrains Mono under Layered Glass, the system monospace on the flat skins. */
val Mono: FontFamily get() = if (Palette.glass) JetBrainsMono else FontFamily.Monospace
/** The human voice, for titles and tile names: Space Grotesk under Layered Glass, the instrument voice otherwise. */
val Human: FontFamily get() = if (Palette.glass) SpaceGrotesk else FontFamily.Monospace

/** Both bundled with their SIL Open Font License (assets/fonts), the same files as the web app. Variable fonts: each
 *  weight is the font's own wght axis, not a faked bold. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private fun variable(res: Int, vararg weights: Int): FontFamily = FontFamily(weights.map { w ->
    Font(res, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
})
val JetBrainsMono: FontFamily by lazy { variable(R.font.jetbrains_mono, 400, 500, 700, 800) }
val SpaceGrotesk: FontFamily by lazy { variable(R.font.space_grotesk, 400, 500, 700) }

/** Reduced motion: the phone's animations are off (Developer options or Accessibility, "Remove animations"). The
 *  ground stops drifting and a press shows as a brightness change instead of a movement. */
object Motion {
    var reduced by mutableStateOf(false); private set
    fun load(ctx: Context) {
        reduced = runCatching { android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    }
}

/** Text colour that reads on a filled [bg]. */
fun inkOn(bg: Color): Color = if (bg.luminance() > 0.45f) Color(0xFF05080A) else Color(0xFFF4F6F8)

// ---- Responsive sizing -------------------------------------------------------------------------------------
enum class ScreenClass { COMPACT, MEDIUM, EXPANDED }

/** Screen-class-aware dimensions: phones scale 1.0, small tablets 1.15, big tablets 1.3; [wide] switches
 *  screens to a two-pane layout (visual left, controls right). */
class Dims(val cls: ScreenClass, val wide: Boolean, val scale: Float, val widthDp: Int, val heightDp: Int,
           /** How the window sits on a foldable's fold right now (FLAT on every other device). */
           val fold: FoldPose = FoldPose.FLAT) {
    val pad: Dp get() = (8f * scale).dp
    val gap: Dp get() = (6f * scale).dp
    val tileMin: Dp get() = (150f * scale).dp
    fun sp(v: Float): TextUnit = (v * scale).sp
    fun dp(v: Float): Dp = (v * scale).dp
}

@Composable
fun rememberDims(): Dims {
    val cfg = LocalConfiguration.current
    val w = cfg.screenWidthDp; val h = cfg.screenHeightDp
    // the fold this window has right now (WindowManager), so it follows the window from display to display
    val fold = FoldState.window.pose
    return remember(w, h, fold) {
        val cls = when { w >= 840 -> ScreenClass.EXPANDED; w >= 600 -> ScreenClass.MEDIUM; else -> ScreenClass.COMPACT }
        // side by side when the screen is on its side; a tablet held upright stacks like a phone, only bigger; a
        // foldable half open like a book puts one pane on each side of the fold
        val wide = (w > h && w >= 560) || w >= 1100 || fold == FoldPose.BOOK
        // half open like a book each half is a phone's page, so it is sized as one: tab names fit without cutting
        val scale = if (fold == FoldPose.BOOK && w / 2 < 600) 1f else when (cls) { ScreenClass.COMPACT -> 1f; ScreenClass.MEDIUM -> 1.15f; ScreenClass.EXPANDED -> 1.3f }
        Dims(cls, wide, scale, w, h, fold)
    }
}

// ---- Surfaces ----------------------------------------------------------------------------------------------
// Flat skins: Mayhem-like solid fills, 1 px edges, small radii. Layered Glass: raised controls on panes (Glass.kt).

/** A control surface: [selected] fills with the tint, otherwise a surface with a thin tinted edge. Under Layered
 *  Glass a capsule: resting on a translucent control fill, selected as the lit capsule (the tint, dark text, a glow). */
fun Modifier.control(tint: Color, selected: Boolean, shape: Shape? = null): Modifier =
    if (Palette.glass) {
        val sh = shape ?: RoundedCornerShape(Glass.rChip)
        if (selected) this.lit(tint, sh) else this.glassCtl(sh)
    } else {
        val sh = shape ?: RoundedCornerShape(6.dp)
        this.clip(sh)
            .background(if (selected) tint else Palette.surface, sh)
            .border(1.dp, if (selected) tint else tint.copy(alpha = 0.45f), sh)
    }

/** A content panel: surface fill with a line edge. Under Layered Glass a raised card, its edge in [tint] when that is
 *  a state color rather than the plain line. */
fun Modifier.panel(tint: Color = Palette.line, shape: Shape? = null): Modifier =
    if (Palette.glass) this.raised(shape ?: RoundedCornerShape(16.dp), edge = if (tint == Palette.line) null else tint.copy(alpha = 0.6f))
    else {
        val sh = shape ?: RoundedCornerShape(8.dp)
        this.clip(sh)
            .background(Palette.surface, sh)
            .border(1.dp, tint.copy(alpha = 0.6f), sh)
    }
