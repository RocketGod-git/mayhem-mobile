package com.rocketgod.mayhem.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rocketgod.mayhem.core.platform.CorePlatform
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * The Android app's default skin, value for value (`app/.../ui/Theme.kt`, [Skin.GLASS]): the desktop build shows the
 * same instrument, so the palette is copied rather than re-tuned. Layered Glass is the phone's default: Mayhem Mobile's
 * paper, line, ink, muted and accents exactly — the waterfall and the spectrum pane read those — with the surfaces
 * lifted a step and the layered look switched on (see [Glass]).
 */
object Palette {
    /** Page background. */
    val paper = Color(0xFF0A0D13)
    /** Raised controls and cards. */
    val surface = Color(0xFF141C2B)
    /** The step above [surface], for insets. */
    val panel = Color(0xFF1C2638)
    /** Hairlines and borders. */
    val line = Color(0xFF2A3348)
    /** Primary text. */
    val ink = Color(0xFFE8ECF4)
    /** Labels, secondary text. */
    val muted = Color(0xFF8D97AB)
    /** The instrument accent: the trace, the interactive chrome. */
    val accent = Color(0xFF4C8DFF)
    /** The secondary accent: signal marks, the meter. */
    val accent2 = Color(0xFFFFAF00)
    val danger = Color(0xFFFF5B52)
    val ok = Color(0xFF3DDC84)
    /** Peak-hold trace colour: the secondary accent unless it is too dark to read over the spectrum. */
    val hold: Color get() = if (accent2.luminance() < 0.15f) ink.copy(alpha = 0.6f) else accent2
}

/**
 * Layered Glass, the phone's default look (`app/.../ui/Glass.kt`): the same tokens, token for token. Three planes —
 * the ground (near-black navy with two soft colour fields), panes (translucent, a hairline brighter along the top), and
 * raised controls on them (cards, chips, buttons) with their own highlight and shadow. Compose has no backdrop blur, so
 * panes are translucent fills over the ground instead.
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
    val muted: Color get() = mutedHi
    /** Strong text: the brighter step under Layered Glass. */
    val ink: Color get() = inkHi
}

/** Pane shape: the phone's 20 dp corners. */
val PaneShape: Shape = RoundedCornerShape(Glass.rPane)
/** Card shape: the phone's 18 dp corners. */
val CardShape: Shape = RoundedCornerShape(Glass.rCard)
/** Control shape: the phone's 12 dp corners. */
val CtlShape: Shape = RoundedCornerShape(Glass.rCtl)
/** Chip shape: the phone's 16 dp corners. */
val ChipShape: Shape = RoundedCornerShape(Glass.rChip)

/** A pane: translucent glass over the ground, a hairline edge brighter along the top, and a long soft shadow. */
fun Modifier.glassPane(shape: Shape = PaneShape, fill: Color = Glass.pane, elevation: Dp = 14.dp): Modifier = this
    .shadow(elevation, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(shape)
    .background(fill, shape)
    .border(1.dp, Brush.verticalGradient(listOf(Glass.lineHi, Glass.line, Glass.line)), shape)

/** A raised card: the 160 degree gradient, a hairline with a top highlight, its own shadow. */
fun Modifier.raised(shape: Shape = CardShape, edge: Color? = null, elevation: Dp = 6.dp): Modifier = this
    .shadow(elevation, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(shape)
    .background(Brush.linearGradient(listOf(Glass.raiseTop, Glass.raiseBottom)), shape)
    .border(
        1.dp,
        if (edge != null) Brush.verticalGradient(listOf(edge.copy(alpha = 0.85f), edge.copy(alpha = 0.55f)))
        else Brush.verticalGradient(listOf(Glass.lineHi, Glass.line)),
        shape,
    )

/** A resting control (chip, toggle, small button): a translucent fill, a hairline, a small shadow. */
fun Modifier.glassCtl(shape: Shape = ChipShape, edge: Color? = null): Modifier = this
    .shadow(3.dp, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(shape)
    .background(Glass.ctl, shape)
    .border(1.dp, edge?.copy(alpha = 0.55f) ?: Glass.ctlLine, shape)

/** The lit state: the colour lightened at the top, a white top highlight and a glow of the same colour under it. */
fun Modifier.lit(tint: Color, shape: Shape = ChipShape, glow: Dp = 8.dp): Modifier = this
    .shadow(glow, shape, clip = false, ambientColor = tint, spotColor = tint)
    .clip(shape)
    .background(Brush.verticalGradient(listOf(lerp(tint, Color.White, 0.36f), tint)), shape)
    .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Transparent)), shape)

/** A recessed well: segment bars, fields, switches. */
fun Modifier.well(shape: Shape = CtlShape): Modifier = this
    .clip(shape)
    .background(Glass.well, shape)
    .border(1.dp, Color(160, 190, 255).copy(alpha = 0.09f), shape)

/**
 * The ground: navy with two soft colour fields (blue top-left, violet bottom-right) drifting a few percent over 40 s,
 * as the phone's [GlassGround] does. It sits behind every pane, so the desktop window opens on the same room.
 */
@Composable
fun GlassGround(modifier: Modifier = Modifier) {
    var t by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = System.nanoTime()
        while (true) {
            delay(250)
            t = ((System.nanoTime() - start) / 1e9f)
        }
    }
    Canvas(modifier.fillMaxSize()) {
        val ph = (sin(t / 40f * PI.toFloat()) + 1f) / 2f
        val dx = size.width * 0.03f * ph
        val dy = size.height * 0.02f * ph
        drawRect(Glass.ground)
        drawRect(
            Brush.radialGradient(
                listOf(Glass.fieldA, Color.Transparent),
                center = Offset(size.width * 0.15f + dx, size.height * 0.10f + dy),
                radius = size.width * 0.95f * (1f + 0.04f * ph),
            ),
        )
        drawRect(
            Brush.radialGradient(
                listOf(Glass.fieldB, Color.Transparent),
                center = Offset(size.width * 0.88f - dx, size.height * 0.72f + dy),
                radius = size.width * 0.85f * (1f + 0.03f * ph),
            ),
        )
    }
}

/** The instrument voice: the bundled JetBrains Mono under Layered Glass, the system monospace when it is missing. */
val Mono: FontFamily = loadJetBrainsMono()

/** UI diagnostics to the installed platform log: the desktop build writes them to its log file and the console. */
internal fun appLog(message: String) {
    val sink = CorePlatform.installed?.log
    if (sink == null) {
        // Nothing is installed yet (the earliest startup lines): stderr still gets the message instead of losing it.
        System.err.println("Mayhem: $message")
        return
    }
    runCatching { sink.log("App", message) }.onFailure {
        // The sink refused the line: stderr still gets it. The sink's own lastError (DesktopLogSink) stays the
        // record of why its file stopped; nothing is added to the UI for it.
        System.err.println("Mayhem: $message")
    }
}

/** The phone's variable font at the weights it registers (400, 500, 700, 800), so a weight is the font's own axis. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private fun loadJetBrainsMono(): FontFamily {
    val file = findFont("JetBrainsMono.ttf", "app/src/main/res/font/jetbrains_mono.ttf")
    if (file == null) {
        appLog("fonts: JetBrainsMono.ttf not found (cwd ${File("").absolutePath}); using system monospace")
        return FontFamily.Monospace
    }
    return try {
        FontFamily(
            listOf(400, 500, 700, 800).map { w ->
                Font(
                    file,
                    FontWeight(w),
                    FontStyle.Normal,
                    FontVariation.Settings(FontVariation.weight(w)),
                )
            },
        )
    } catch (e: Exception) {
        appLog(
            "fonts: cannot load ${file.absolutePath} (${e.javaClass.name}: ${e.message}); using system monospace\n" +
                e.stackTraceToString(),
        )
        FontFamily.Monospace
    }
}

/** The repo's own font file: the app's res/font copy or the web app's assets, from the run or build directory. */
private fun findFont(asset: String, androidRes: String): File? {
    // A packaged app image carries `desktop/resources` here; the repo files below only exist when running from source.
    val packaged = System.getProperty("compose.application.resources.dir")?.let { File("$it/fonts/$asset") }
    if (packaged != null && packaged.isFile) return packaged
    val roots = listOf("", "..", "../..", "../../..")
    for (r in roots) {
        for (name in listOf("web/assets/fonts/$asset", androidRes)) {
            val f = File(if (r.isEmpty()) name else "$r/$name")
            if (f.isFile) return f
        }
    }
    return null
}

/** Material3 dark scheme built from the palette, so every stock component lands on the phone's colours. */
val MayhemColors: ColorScheme = darkColorScheme(
    primary = Palette.accent,
    onPrimary = Palette.paper,
    primaryContainer = Palette.accent.copy(alpha = 0.22f),
    onPrimaryContainer = Glass.ink,
    secondary = Palette.accent2,
    onSecondary = Palette.paper,
    tertiary = Palette.accent2,
    background = Glass.ground,
    onBackground = Glass.ink,
    surface = Glass.paneSolid,
    onSurface = Glass.ink,
    surfaceVariant = Palette.panel,
    onSurfaceVariant = Glass.muted,
    surfaceContainer = Glass.paneSolid,
    surfaceContainerHigh = Palette.panel,
    outline = Glass.line,
    outlineVariant = Glass.line,
    error = Palette.danger,
    onError = Palette.paper,
)
