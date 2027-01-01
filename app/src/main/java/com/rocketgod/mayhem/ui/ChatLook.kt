package com.rocketgod.mayhem.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.rocketgod.mayhem.core.chat.ChatAvatars
import kotlin.math.roundToInt

// The chat look shared with Wardrive Go: each author gets a 2 or 3 hue gradient picked from their name, drawn on the
// name (with a slow light sweep), the avatar ring, the avatar letter and the reply quote. Same name, same colors on
// Android, web and Apple.

private val NameCombos: List<List<Color>> = listOf(
    listOf(Color(0xFF00E5FF), Color(0xFF8B5CFF)),                       // cyan to violet
    listOf(Color(0xFFFF3CAC), Color(0xFFFFC93C)),                       // magenta to gold
    listOf(Color(0xFFB6FF3B), Color(0xFF00E5FF)),                       // lime to cyan
    listOf(Color(0xFFFF6A3D), Color(0xFFFF2E93)),                       // ember to magenta
    listOf(Color(0xFFA06BFF), Color(0xFFFF3CAC), Color(0xFFFFD24A)),    // violet, magenta, gold
    listOf(Color(0xFFFFD24A), Color(0xFFFF6A3D)),                       // gold to ember
    listOf(Color(0xFF2BFFC6), Color(0xFFC6FF4A)),                       // aqua to lime
    listOf(Color(0xFF7FD8FF), Color(0xFFB18CFF)),                       // ice to violet
    listOf(Color(0xFFFF4FD8), Color(0xFF3DE7FF)),                       // magenta to cyan
    listOf(Color(0xFFFF5E3A), Color(0xFFFFC93C), Color(0xFFB6FF3B)),    // ember, gold, lime
    listOf(Color(0xFF8B5CFF), Color(0xFF3DE7FF), Color(0xFF8CFF6B)),    // violet, cyan, lime
    listOf(Color(0xFFFF5C8A), Color(0xFFFFA14A)),                       // rose to orange
)

/** djb2 over the lower-cased name's code points, unsigned 64-bit wrapping (web and Apple do the same). */
private fun nameHash(name: String): Long {
    var h = 5381L
    val s = name.lowercase()
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        h = h * 33 + cp.toLong()
        i += Character.charCount(cp)
    }
    return h
}

fun chatNameHues(name: String): List<Color> =
    NameCombos[java.lang.Long.remainderUnsigned(nameHash(name), NameCombos.size.toLong()).toInt()]

fun chatNameColor(name: String): Color = chatNameHues(name).first()

/** One sweep phase (0..1, 3.6 s loop) shared by every name in the list; fixed at 0 with reduce motion. */
@Composable
fun rememberChatSheen(): State<Float> {
    if (Motion.reduced) return remember { mutableFloatStateOf(0f) }
    return rememberInfiniteTransition(label = "chatSheen")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(3600, easing = LinearEasing), RepeatMode.Restart), label = "chatSheenPhase")
}

/** The author name in its gradient with a narrow light sweep and a soft glow (gold for the owner). One line. */
@Composable
fun ChatGradientName(name: String, sheen: State<Float>, fontSize: TextUnit, modifier: Modifier = Modifier, owner: Boolean = false) {
    val hues = remember(name) { chatNameHues(name) }
    val span = with(LocalDensity.current) { 140.dp.toPx() }
    val c0 = hues.first()
    val c1 = if (hues.size >= 3) hues[1] else lerp(hues.first(), hues.last(), 0.5f)
    val c2 = hues.last()
    val p = sheen.value * 2f
    val x0 = p * span
    val y0 = p * span * 0.3f
    val brush = Brush.linearGradient(
        0f to c0, 0.42f to c1, 0.5f to lerp(c1, Color.White, 0.7f), 0.58f to c1, 1f to c2,
        start = Offset(x0, y0), end = Offset(x0 + span, y0 + span * 0.3f), tileMode = TileMode.Mirror,
    )
    Text(name, modifier = modifier, maxLines = 1, overflow = TextOverflow.Clip, softWrap = false,
        style = TextStyle(brush = brush, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = fontSize,
            shadow = if (owner) Shadow(RoleGoldLight.copy(alpha = 0.75f), Offset.Zero, 14f) else Shadow(c0.copy(alpha = 0.55f), Offset.Zero, 10f)))
}

/**
 * A chat avatar by uid: their photo filling the circle, their emoji or picture reaction centered on a circle tinted
 * with their name gradient, else the default (the tinted circle, a gradient ring and a gradient first letter). Owners
 * and mods get a thin role ring just outside it. [uid] null = the letter avatar only, no lookup.
 */
@Composable
fun ChatAvatar(name: String, size: Dp, owner: Boolean, mod: Boolean, modifier: Modifier = Modifier, uid: String? = null) {
    val ctx = LocalContext.current
    val all by ChatAvatars.state.collectAsState()
    if (!uid.isNullOrBlank()) LaunchedEffect(uid) { ChatAvatars.ensure(ctx, uid) }
    val av = if (uid.isNullOrBlank()) null else all[uid]
    val table by EmojiStore.table.collectAsState()
    val key = av?.emoji?.takeIf { reactShown(it, table) }
    val bmp by produceState<android.graphics.Bitmap?>(null, uid, av?.ts, av?.hasImg) {
        value = if (uid != null && av != null && av.hasImg) ChatAvatars.bitmap(ctx, uid, av) else null
    }
    val cols = remember(name) { chatNameHues(name) }
    val ring = Brush.linearGradient(cols)
    val tint = Brush.linearGradient(cols.map { it.copy(alpha = 0.28f) })
    val role = roleRing(owner, mod)
    val d = LocalDensity.current
    Box(modifier.size(size).then(if (role != null) Modifier.drawWithContent {
        drawContent()
        drawCircle(role, radius = this.size.minDimension / 2f + 2.5.dp.toPx(), style = Stroke(1.5.dp.toPx()))
    } else Modifier), contentAlignment = Alignment.Center) {
        val b = bmp
        when {
            b != null -> Image(b.asImageBitmap(), name, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
            key != null -> {
                Box(Modifier.size(size).clip(CircleShape).background(tint, CircleShape))
                val sp = with(d) { (size * 0.5f).toSp().value }.roundToInt().coerceAtLeast(1)
                ReactGlyph(key, reactEmoji(key, table) ?: "", sp, spriteDp = size * 0.64f)
            }
            else -> {
                Box(Modifier.size(size).clip(CircleShape).background(tint, CircleShape).border(1.5.dp, ring, CircleShape))
                val t = name.trim()
                val initial = if (t.isEmpty()) "?" else t.substring(0, t.offsetByCodePoints(0, 1)).uppercase()
                Text(initial, maxLines = 1, softWrap = false,
                    style = TextStyle(brush = ring, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = with(d) { (size * 0.44f).toSp() }))
            }
        }
    }
}

/** The curved connector from the 36 avatar's center up and over to the text column, drawn before a reply quote. */
@Composable
fun ReplyConnector(modifier: Modifier = Modifier) {
    val line = Palette.muted.copy(alpha = 0.6f)
    Canvas(modifier.size(27.dp, 10.dp)) {
        val sw = 2.dp.toPx(); val r = 6.dp.toPx()
        val p = Path().apply {
            moveTo(sw / 2f, size.height); lineTo(sw / 2f, r)
            quadraticTo(sw / 2f, sw / 2f, r, sw / 2f); lineTo(size.width, sw / 2f)
        }
        drawPath(p, line, style = Stroke(width = sw))
    }
}
