package com.rocketgod.mayhem.ui

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.chat.ChatLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.random.Random

// Picture (sprite) reactions, ported from Wardrive Go: the TPP catalog (assets/reactions_tpp.json: x_tpp, peen,
// x_doubloon, x_loot and the 135 Pirates' Plunder emoji), their art, the glyph that draws any reaction key, and the
// picture rain the TPP skull and peen play over the chat.

/**
 * The TPP catalog and its art. Stills are res/drawable-nodpi, animated ones res/raw GIFs (both looked up by the
 * catalog's `img` name, so res/raw/keep_reactions.xml keeps them from resource shrinking). A key whose art is missing
 * from this build stays unknown and is hidden, like any other unknown picture key.
 *
 * Each GIF is decoded ONCE per app run into a single shared AnimatedImageDrawable (API 28+). Drawn into Compose's
 * hardware canvas, RenderThread runs the animation itself, so every chip, strip and picker cell showing it moves with
 * no recomposition and no per-view decode. Older Android shows the first frame (BitmapFactory), also decoded once.
 */
object ReactSprites {
    class Art(val entry: ChatLogic.SpriteEntry, val still: Int, val gif: Int)

    class Loaded(val catalog: ChatLogic.SpriteCatalog, val art: Map<String, Art>) {
        /** Picker order: the 4 customs, then the 135 server emoji, only those with art. */
        val custom: List<ChatLogic.SpriteEntry> = catalog.custom.filter { it.k in art }
        val server: List<ChatLogic.SpriteEntry> = catalog.server.filter { it.k in art }
        val all: List<ChatLogic.SpriteEntry> = custom + server
    }

    /** Null until [ensure] has read the catalog. Snapshot state, so composables that read it recompose when it lands. */
    var loaded by mutableStateOf<Loaded?>(null); private set
    @Volatile private var loading = false

    private val anims = mutableStateMapOf<String, android.graphics.drawable.Drawable>()
    private val frames = mutableStateMapOf<String, ImageBitmap>()
    private val started = HashSet<String>()

    /** Read the catalog and resolve each entry's art, once, off the main thread. Call from the main thread. */
    @android.annotation.SuppressLint("DiscouragedApi")   // by-name lookup is the point: the list comes from the json
    suspend fun ensure(ctx: Context) {
        if (loaded != null || loading) return
        loading = true
        val app = ctx.applicationContext
        val l = withContext(Dispatchers.IO) {
            runCatching {
                val json = app.assets.open("reactions_tpp.json").use { it.readBytes().toString(Charsets.UTF_8) }
                val cat = ChatLogic.parseSpriteCatalog(json) ?: return@runCatching null
                val res = app.resources
                val pkg = app.packageName
                val art = HashMap<String, Art>()
                for (e in cat.all) {
                    val gid = if (e.anim) res.getIdentifier(e.img, "raw", pkg) else 0
                    val sid = if (gid == 0) res.getIdentifier(e.img, "drawable", pkg) else 0
                    if (gid == 0 && sid == 0) continue
                    art[e.k] = Art(e, sid, gid)
                }
                Loaded(cat, art)
            }.getOrNull()
        }
        loading = false
        if (l != null) loaded = l
    }

    /** Whether [key] is a picture this build can draw (false until the catalog is loaded). */
    fun has(key: String): Boolean = loaded?.art?.containsKey(key) == true

    fun name(key: String): String = loaded?.art?.get(key)?.entry?.n ?: key

    /** Decode [key]'s GIF once (no-op if it's a still, already decoded, or in flight). Call from the main thread. */
    internal suspend fun ensureGif(ctx: Context, key: String) {
        val id = loaded?.art?.get(key)?.gif?.takeIf { it != 0 } ?: return
        synchronized(started) { if (!started.add(key)) return }
        val app = ctx.applicationContext
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val d = withContext(Dispatchers.IO) { runCatching { decodeAnim(app, id) }.getOrNull() }
            if (d != null) {
                if (d is android.graphics.drawable.AnimatedImageDrawable) d.start()
                anims[key] = d
                return
            }
        }
        val b = withContext(Dispatchers.IO) { runCatching { android.graphics.BitmapFactory.decodeResource(app.resources, id) }.getOrNull() }
        if (b != null) frames[key] = b.asImageBitmap()
    }

    @androidx.annotation.RequiresApi(28)
    private fun decodeAnim(ctx: Context, id: Int): android.graphics.drawable.Drawable {
        val d = android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(ctx.resources, id))
        if (d is android.graphics.drawable.AnimatedImageDrawable) d.repeatCount = android.graphics.drawable.AnimatedImageDrawable.REPEAT_INFINITE
        d.setBounds(0, 0, d.intrinsicWidth.coerceAtLeast(1), d.intrinsicHeight.coerceAtLeast(1))
        return d
    }

    internal fun anim(key: String): android.graphics.drawable.Drawable? = anims[key]
    internal fun frame(key: String): ImageBitmap? = frames[key]
}

/** Whether a reader should show [key]: a picture the catalog knows, or an emoji that draws. */
fun reactShown(key: String, t: EmojiStore.Loaded?): Boolean =
    if (ChatLogic.isSpriteKey(key)) ReactSprites.has(key) else reactEmoji(key, t) != null

/**
 * A reaction drawn: a picture key as its image (aspect-fit in a [spriteDp] square, animated GIFs moving), any other key
 * as the [emoji] text at [sizeSp]. By default the picture is 1.2x the emoji size, the size an emoji draws at, so they match.
 */
@Composable
fun ReactGlyph(key: String, emoji: String, sizeSp: Int, spriteDp: Dp = with(LocalDensity.current) { (sizeSp * 1.2f).sp.toDp() }) {
    val art = if (ChatLogic.isSpriteKey(key)) ReactSprites.loaded?.art?.get(key) else null
    when {
        art == null -> Text(emoji, fontSize = sizeSp.sp)
        art.still != 0 -> Image(painterResource(art.still), art.entry.n, Modifier.size(spriteDp), contentScale = ContentScale.Fit)
        else -> SpriteGif(key, spriteDp)
    }
}

/** An animated picture, aspect-fit in a [sizeDp] square: the shared GIF drawable, or its first frame before API 28. */
@Composable
private fun SpriteGif(key: String, sizeDp: Dp) {
    val ctx = LocalContext.current
    LaunchedEffect(key) { ReactSprites.ensureGif(ctx, key) }
    val d = ReactSprites.anim(key)
    val f = ReactSprites.frame(key)
    when {
        d != null -> Box(Modifier.size(sizeDp).drawBehind {
            val iw = d.bounds.width().toFloat(); val ih = d.bounds.height().toFloat()
            val s = minOf(size.width / iw, size.height / ih)
            drawIntoCanvas { c ->
                val nc = c.nativeCanvas
                val save = nc.save()
                nc.translate((size.width - iw * s) / 2f, (size.height - ih * s) / 2f)
                nc.scale(s, s)
                d.draw(nc)
                nc.restoreToCount(save)
            }
        })
        f != null -> Image(f, ReactSprites.name(key), Modifier.size(sizeDp), contentScale = ContentScale.Fit)
        else -> Spacer(Modifier.size(sizeDp))
    }
}

/** One falling picture: a random spawn point, fall speed, size and lazy tumble. */
private class FallingSprite(val x: Float, val delay: Float, val speed: Float, val sizeF: Float, val drift: Float, val spinPhase: Float, val spinSpeed: Float)

/**
 * ~3 s, 22 copies of a picture ([spriteRes]) falling from the top at random spots, sizes (11 to 20% of the width) and
 * speeds, each in a lazy tumble, fading out at the end. Wardrive Go's GoldCoinRain sprite mode: the TPP skull rains
 * doubloons, peen rains peens. Canvas only, so touches go straight through.
 */
@Composable
internal fun SpriteRain(spriteRes: Int, modifier: Modifier = Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(3000, easing = LinearEasing)); done = true }
    if (done) return
    val sprite = ImageBitmap.imageResource(spriteRes)
    val bits = remember {
        val r = Random(System.nanoTime())
        List(22) {
            FallingSprite(r.nextFloat(), r.nextFloat() * 0.55f, 0.85f + r.nextFloat(), 0.11f + r.nextFloat() * 0.09f,
                (r.nextFloat() - 0.5f) * 0.10f, r.nextFloat() * 6.283f, (2f + r.nextFloat() * 8f) * (if (r.nextBoolean()) 1f else -1f))
        }
    }
    val aspect = if (sprite.width > 0) sprite.height.toFloat() / sprite.width else 1f
    Canvas(modifier.fillMaxSize()) {
        val fade = (1f - (p.value - 0.82f) / 0.18f).coerceIn(0f, 1f)
        if (fade <= 0.02f) return@Canvas
        val w = size.width; val h = size.height
        for (b in bits) {
            val t = (p.value - b.delay) * b.speed
            if (t <= 0f || t >= 1.15f) continue
            val sw = w * b.sizeF; val sh = sw * aspect
            val cy = t * (h + sh) - sh / 2f
            val cx = (b.x + b.drift * t) * w
            val angle = Math.toDegrees((b.spinPhase + b.spinSpeed * t).toDouble()).toFloat()
            rotate(degrees = angle, pivot = Offset(cx, cy)) {
                drawImage(sprite, dstOffset = IntOffset((cx - sw / 2f).roundToInt(), (cy - sh / 2f).roundToInt()),
                    dstSize = IntSize(sw.roundToInt(), sh.roundToInt()), alpha = fade)
            }
        }
    }
}
