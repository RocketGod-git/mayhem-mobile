package com.rocketgod.mayhem.ui

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.chat.Chat
import com.rocketgod.mayhem.core.chat.ChatLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// Mayhem Chat reactions v2: the emoji table, the picker, the quick strip, animated chips, the effects over the chat,
// WHO REACTED, and the OWNER / MOD badges. The rules (strip order, usage, effects, search) are in ChatLogic.

// ---------------------------------------------------------------- emoji table (assets/emoji.json)

/** The picker's table: what this phone can draw, and each key's best spelling. Loaded once, off the main thread. */
object EmojiStore {
    class Loaded(val cats: List<String>, val entries: List<ChatLogic.EmojiEntry>, val byKey: Map<String, String>) {
        val byCat: List<List<ChatLogic.EmojiEntry>> = cats.indices.map { c -> entries.filter { it.c == c } }
    }

    val table = MutableStateFlow<Loaded?>(null)
    @Volatile private var loading = false

    suspend fun ensure(ctx: Context) {
        if (table.value != null || loading) return
        loading = true
        val t = withContext(Dispatchers.IO) {
            runCatching {
                val json = ctx.applicationContext.assets.open("emoji.json").use { it.readBytes().toString(Charsets.UTF_8) }
                val raw = ChatLogic.parseEmojiTable(json) ?: return@runCatching null
                val paint = android.graphics.Paint()
                // Hide what this OS can't draw (newer than its emoji font); up to Emoji 11 is on every API we run.
                val ok = raw.emoji.filter { it.v <= 11.0 || runCatching { paint.hasGlyph(it.e) }.getOrDefault(false) }
                val byKey = HashMap<String, String>(ok.size * 2)
                for (x in ok) ChatLogic.reactionKey(x.e)?.let { byKey.putIfAbsent(it, x.e) }
                Loaded(raw.cats, ok, byKey)
            }.getOrNull()
        }
        loading = false
        if (t != null) table.value = t
    }
}

/** How a key draws: the table's spelling, else the decoded key. */
fun reactEmoji(key: String, t: EmojiStore.Loaded?): String? = t?.byKey?.get(key) ?: ChatLogic.displayKey(key)

private val RxGold = Color(0xFFF0B232)

// ---------------------------------------------------------------- quick strip (message sheet)

/** 11 emoji (favorites, most used, then the defaults) and a + that opens the picker; yours have the accent border. */
@Composable
fun ReactQuickStrip(mine: Set<String>, onPick: (String) -> Unit, onMore: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { ReactSprites.ensure(ctx) }
    val ver by Chat.reactPrefsVersion.collectAsState()
    val t by EmojiStore.table.collectAsState()
    val sprites = ReactSprites.loaded
    val keys = remember(ver, sprites) { ChatLogic.quickStrip(Chat.reactFavs(), Chat.reactUsage()) { k -> !ChatLogic.isSpriteKey(k) || ReactSprites.has(k) } }
    val cells: List<String?> = keys + listOf(null)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in cells.chunked(6)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (k in row) {
                val on = k != null && k in mine
                Box(Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (on) Palette.accent.copy(alpha = 0.14f) else Palette.panel)
                    .border(1.dp, if (on) Palette.accent else Palette.line, RoundedCornerShape(12.dp))
                    .clickable { if (k != null) onPick(k) else onMore() }, contentAlignment = Alignment.Center) {
                    if (k == null) Text("+", color = Palette.accent, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    else ReactGlyph(k, reactEmoji(k, t) ?: "", 24, spriteDp = 30.dp)
                }
            }
            repeat(6 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

// ---------------------------------------------------------------- picker sheet

private class PickSection(val title: String, val items: List<Pair<String, String>>)

/**
 * The picker: a search field, then FAVORITES (when any), FREQUENTLY USED (when any), MAYHEM, TPP (the Wardrive Go
 * pictures: the TPP skull, peen, the doubloon and the chest, then the 135 Pirates' Plunder emoji) and the 9 Unicode
 * categories. Search covers the pictures' names and words too, pictures first. Long-press stars or unstars. Picking
 * calls [onPick] with the key and closes. [selected] = keys you have.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun EmojiPickerSheet(selected: Set<String>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { EmojiStore.ensure(ctx) }
    LaunchedEffect(Unit) { ReactSprites.ensure(ctx) }
    val t by EmojiStore.table.collectAsState()
    val sprites = ReactSprites.loaded
    val ver by Chat.reactPrefsVersion.collectAsState()
    val haptic = LocalHapticFeedback.current
    var q by remember { mutableStateOf("") }
    val h = LocalConfiguration.current.screenHeightDp.dp * 0.5f
    val favs = remember(ver) { Chat.reactFavs() }
    val sections = remember(ver, t, favs, sprites) {
        val tt = t ?: return@remember emptyList()
        fun pair(k: String) = if (reactShown(k, tt)) reactEmoji(k, tt)?.let { k to it } else null
        buildList {
            if (favs.isNotEmpty()) add(PickSection("FAVORITES", favs.mapNotNull(::pair)))
            val freq = ChatLogic.frequent(Chat.reactUsage())
            if (freq.isNotEmpty()) add(PickSection("FREQUENTLY USED", freq.mapNotNull(::pair)))
            add(PickSection("MAYHEM", ChatLogic.MAYHEM_REACTS.mapNotNull { e -> ChatLogic.reactionKey(e)?.let { it to e } }))
            if (sprites != null && sprites.all.isNotEmpty()) add(PickSection("TPP", sprites.all.map { it.k to (ChatLogic.displayKey(it.k) ?: "") }))
            tt.cats.forEachIndexed { i, c ->
                add(PickSection(c.uppercase(), tt.byCat[i].mapNotNull { x -> ChatLogic.reactionKey(x.e)?.let { it to x.e } }))
            }
        }
    }
    val results = remember(q, t, sprites) {
        val tt = t ?: return@remember emptyList()
        val pics = sprites?.let { ChatLogic.searchSprites(it.all, q) }.orEmpty().map { it.k to (ChatLogic.displayKey(it.k) ?: "") }
        pics + ChatLogic.searchEmoji(tt.entries, q).mapNotNull { x -> ChatLogic.reactionKey(x.e)?.let { it to x.e } }
    }
    val searching = q.isNotBlank()
    // a fling's leftover stays in the grid instead of moving the sheet (no bounce); a drag past the top still closes it
    val stopFling = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.SideEffect) available else Offset.Zero
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity = available
        }
    }
    val star: (String) -> Unit = { k ->
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        val on = Chat.toggleReactFav(k)
        android.widget.Toast.makeText(ctx, if (on) "Added to favorites" else "Removed from favorites", android.widget.Toast.LENGTH_SHORT).show()
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Palette.surface,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Palette.line) }) {
        Column(Modifier.fillMaxWidth().height(h)) {
            BasicTextField(q, { q = it.take(40) }, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(color = Palette.ink, fontFamily = Mono, fontSize = 14.sp),
                cursorBrush = SolidColor(Palette.accent),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(10.dp)).background(Palette.paper)
                        .border(1.dp, if (q.isNotEmpty()) Palette.accent else Palette.line, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart) {
                        if (q.isEmpty()) Text("Search emoji", color = Palette.muted, fontFamily = Mono, fontSize = 14.sp)
                        inner()
                    }
                })
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val tt = t
                when {
                    tt == null -> Text("Loading emoji", color = Palette.muted, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
                    searching && results.isEmpty() -> Text("No emoji found", color = Palette.muted, fontFamily = Mono, fontSize = 13.sp,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp))
                    else -> LazyVerticalGrid(GridCells.Adaptive(40.dp), modifier = Modifier.fillMaxSize().nestedScroll(stopFling).padding(horizontal = 8.dp)) {
                        val shown = if (searching) listOf(PickSection("RESULTS", results)) else sections
                        shown.forEachIndexed { si, s ->
                            item(key = "h$si:${s.title}", span = { GridItemSpan(maxLineSpan) }) {
                                Text(s.title, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 1.sp,
                                    softWrap = false, modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp))
                            }
                            s.items.forEachIndexed { ii, (k, e) ->
                                item(key = "e$si:$ii:$k") {
                                    val on = k in selected
                                    Box(Modifier.height(40.dp).clip(RoundedCornerShape(10.dp))
                                        .background(if (on) Palette.accent.copy(alpha = 0.22f) else Color.Transparent)
                                        .combinedClickable(onClick = { onPick(k); onDismiss() }, onLongClick = { star(k) }),
                                        contentAlignment = Alignment.Center) {
                                        ReactGlyph(k, e, 26, spriteDp = 34.dp)
                                        if (k in favs && s.title != "FAVORITES") Text("★", color = RxGold, fontSize = 9.sp,
                                            modifier = Modifier.align(Alignment.TopEnd).padding(end = 2.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- chips with animation

data class ReactChip(val key: String, val count: Int, val mine: Boolean)

/**
 * Chips under a message, then the add chip ([onAdd], only while there is a reaction).
 *  - your add on a chip: spring 1 to 1.3 to 1, the count rolls up, 6 small copies burst out of it;
 *  - a new chip scales in from 0 (with the burst when it's yours); someone else's live: a gentle pulse and a roll;
 *  - removing: the count rolls down, the chip shrinks out at 0.
 * Reduce motion: no burst, instant changes. Chips keep their place; new ones join the end.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReactChipRow(chips: List<ReactChip>, table: EmojiStore.Loaded?, onToggle: (String) -> Unit, onLong: (String) -> Unit, onAdd: () -> Unit) {
    val reduce = Motion.reduced
    val firstIds = remember { chips.filter { it.count > 0 }.map { it.key }.toMutableSet() }
    val order = remember { mutableStateListOf<String>().apply { addAll(chips.filter { it.count > 0 }.map { it.key }) } }
    LaunchedEffect(chips) { chips.forEach { if (it.count > 0 && it.key !in order) order.add(it.key) } }
    // a chip arriving this very frame is drawn at once (the effect above adds it for good)
    val pending = chips.filter { it.count > 0 && it.key !in order }.map { it.key }
    val ids = order.toList() + pending
    if (ids.isEmpty()) return
    val byKey = chips.associateBy { it.key }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ids.forEach { k ->
            key(k) {
                val c = byKey[k] ?: ReactChip(k, 0, false)
                ChipView(c, reactEmoji(k, table) ?: "", isNew = k !in firstIds, reduce = reduce,
                    onToggle = { onToggle(k) }, onLong = { onLong(k) }, onGone = { order.remove(k); firstIds.remove(k) })
            }
        }
        if (chips.any { it.count > 0 }) {
            Box(Modifier.height(26.dp).clip(RoundedCornerShape(12.dp)).background(Palette.panel)
                .border(1.dp, Palette.line, RoundedCornerShape(12.dp)).clickable { onAdd() }.padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center) { AddReactionGlyph(Palette.muted, 16.dp) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChipView(c: ReactChip, emoji: String, isNew: Boolean, reduce: Boolean, onToggle: () -> Unit, onLong: () -> Unit, onGone: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val scale = remember { Animatable(if (isNew && !reduce) 0f else 1f) }
    var prevCount by remember { mutableIntStateOf(if (isNew) 0 else c.count) }
    var prevMine by remember { mutableStateOf(if (isNew) false else c.mine) }
    var lastShown by remember { mutableIntStateOf(c.count.coerceAtLeast(1)) }
    var burst by remember { mutableIntStateOf(0) }
    var waves by remember { mutableIntStateOf(0) }
    LaunchedEffect(c.count, c.mine) {
        val n = c.count; val was = prevCount
        val mineAdded = c.mine && !prevMine
        prevCount = n; prevMine = c.mine
        if (n > 0) lastShown = n
        if (reduce) { if (n == 0) onGone() else scale.snapTo(1f); return@LaunchedEffect }
        if (mineAdded && n > 0) { burst++; if (ChatLogic.fxFor(c.key) == ChatLogic.Fx.WAVES) waves++ }
        when {
            n == 0 -> { scale.animateTo(0f, tween(180)); onGone() }
            was == 0 -> scale.animateTo(1f, spring(dampingRatio = 0.42f, stiffness = 420f))
            n > was && mineAdded -> { scale.animateTo(1.3f, tween(110)); scale.animateTo(1f, spring(dampingRatio = 0.38f, stiffness = 520f)) }
            n > was -> { scale.animateTo(1.12f, tween(140)); scale.animateTo(1f, tween(220)) }
            n < was -> if (scale.value != 1f) scale.animateTo(1f, tween(120))
        }
    }
    val shown = if (c.count > 0) c.count else lastShown
    Box(contentAlignment = Alignment.Center) {
        if (waves > 0 && !reduce) key("w$waves") { WaveRings() }
        Row(Modifier.graphicsLayer { scaleX = scale.value; scaleY = scale.value }
            .height(26.dp).clip(RoundedCornerShape(12.dp))
            .background(if (c.mine) Palette.accent.copy(alpha = 0.14f) else Palette.panel)
            .border(1.dp, if (c.mine) Palette.accent else Palette.line, RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onToggle, onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onLong() })
            .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ReactGlyph(c.key, emoji, 14, spriteDp = 18.dp)
            Spacer(Modifier.width(4.dp))
            val col = if (c.mine) Palette.accent else Palette.ink
            if (reduce) Text("$shown", color = col, fontFamily = Mono, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            else AnimatedContent(targetState = shown, transitionSpec = {
                val up = targetState > initialState
                (slideInVertically(tween(220)) { if (up) it else -it } + fadeIn(tween(220)))
                    .togetherWith(slideOutVertically(tween(220)) { if (up) -it else it } + fadeOut(tween(160)))
                    .using(SizeTransform(clip = true))
            }, label = "rxCount") { v -> Text("$v", color = col, fontFamily = Mono, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        }
        if (burst > 0 && !reduce) key("b$burst") { Burst(c.key, emoji) }
    }
}

/** 6 small copies (the picture, for a picture key) flying up and out of the chip at slight random angles, fading over ~650 ms. */
@Composable
private fun Burst(rxKey: String, emoji: String) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(650, easing = LinearEasing)); done = true }
    if (done) return
    val d = LocalDensity.current
    val spread = remember { listOf(-2.5f, -1.5f, -0.5f, 0.5f, 1.5f, 2.5f).map { it + (Math.random().toFloat() - 0.5f) * 0.6f } }
    val lifts = remember { List(6) { 28f + (Math.random() * 14).toFloat() } }
    spread.forEachIndexed { i, sx ->
        Box(Modifier.offset {
            val t = p.value; val ease = 1f - (1f - t) * (1f - t)
            IntOffset((with(d) { 8.dp.toPx() } * sx * ease).roundToInt(), (-with(d) { lifts[i].dp.toPx() } * ease).roundToInt())
        }.graphicsLayer { val t = p.value; alpha = (1f - t).coerceIn(0f, 1f); val s = 1f - 0.35f * t; scaleX = s; scaleY = s }) {
            ReactGlyph(rxKey, emoji, 11, spriteDp = 14.dp)
        }
    }
}

/** 3 accent rings expanding out of a chip, 150 ms apart, ~900 ms (the 📡 📶 🛰️ effect). Draws outside the chip. */
@Composable
private fun WaveRings() {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1200, easing = LinearEasing)); done = true }
    if (done) return
    val accent = Palette.accent
    Canvas(Modifier.size(1.dp)) {
        val total = 1200f
        for (i in 0 until 3) {
            val t = ((p.value * total - i * 150f) / 900f)
            if (t <= 0f || t >= 1f) continue
            val r = (14 + 46 * t).dp.toPx()
            drawCircle(accent.copy(alpha = 0.8f * (1f - t)), radius = r, center = Offset(size.width / 2, size.height / 2), style = Stroke(width = 2.dp.toPx()))
        }
    }
}

/** A smiley with a plus, the add-reaction chip. */
@Composable
fun AddReactionGlyph(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val sw = w * 0.09f
        val c = Offset(w * 0.44f, w * 0.56f); val r = w * 0.38f
        drawCircle(color, radius = r, center = c, style = Stroke(sw))
        drawCircle(color, radius = sw * 0.75f, center = Offset(c.x - r * 0.38f, c.y - r * 0.22f))
        drawCircle(color, radius = sw * 0.75f, center = Offset(c.x + r * 0.38f, c.y - r * 0.22f))
        drawArc(color, 20f, 140f, false, topLeft = Offset(c.x - r * 0.55f, c.y - r * 0.45f), size = Size(r * 1.1f, r * 1.1f), style = Stroke(sw, cap = StrokeCap.Round))
        // the plus, top right, on a cleared corner
        val px = w * 0.84f; val py = w * 0.16f; val pl = w * 0.15f
        drawLine(color, Offset(px - pl, py), Offset(px + pl, py), sw, StrokeCap.Round)
        drawLine(color, Offset(px, py - pl), Offset(px, py + pl), sw, StrokeCap.Round)
    }
}

/** The double-tap ❤️ over a message: 0 to 1.4 to 1.0, then it fades up, ~800 ms. */
@Composable
fun BigPop(emoji: String, modifier: Modifier = Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(800, easing = LinearEasing)); done = true }
    if (done) return
    val d = LocalDensity.current
    Text(emoji, fontSize = 56.sp, modifier = modifier.graphicsLayer {
        val t = p.value
        val s = when {
            t < 0.3f -> 1.4f * (t / 0.3f)
            t < 0.5f -> 1.4f - 0.4f * ((t - 0.3f) / 0.2f)
            else -> 1f
        }
        scaleX = s; scaleY = s
        alpha = if (t < 0.6f) 1f else (1f - (t - 0.6f) / 0.4f).coerceIn(0f, 1f)
        translationY = if (t < 0.6f) 0f else -with(d) { 30.dp.toPx() } * ((t - 0.6f) / 0.4f)
    })
}

// ---------------------------------------------------------------- effects over the whole chat

/** The effect playing over the chat after your add (never synced, never takes a touch). */
object ChatFx {
    var fx by mutableStateOf<ChatLogic.Fx?>(null); private set
    var emoji by mutableStateOf(""); private set
    var seq by mutableLongStateOf(0L); private set

    /** You added [key]: play its effect, if it has one other than the chip's own rings. */
    fun play(key: String, shown: String) {
        if (Motion.reduced) return
        val f = ChatLogic.fxFor(key) ?: return
        if (f == ChatLogic.Fx.WAVES) return
        fx = f; emoji = shown; seq++
    }
}

/** Draws [ChatFx] over its parent. Only Canvas and plain Text, so touches go straight through. DOUBLOONS and PEEN rain
 *  a picture ([SpriteRain]), like Wardrive Go's TPP skull and peen; PIRATE rains the doubloon too. */
@Composable
fun ChatFxLayer(modifier: Modifier = Modifier) {
    val seq = ChatFx.seq
    if (seq == 0L || Motion.reduced) return
    key(seq) {
        when (ChatFx.fx) {
            ChatLogic.Fx.HEARTS -> FloatUp(ChatFx.emoji, modifier)
            ChatLogic.Fx.SIREN -> SirenFlash(modifier)
            ChatLogic.Fx.CONFETTI -> Confetti(modifier)
            ChatLogic.Fx.ROCKET -> RocketLaunch(modifier)
            ChatLogic.Fx.MONEY -> EmojiRain(ChatFx.emoji, modifier)
            ChatLogic.Fx.LIGHTNING -> Lightning(modifier)
            ChatLogic.Fx.DOUBLOONS -> SpriteRain(com.rocketgod.mayhem.R.drawable.rx_doubloon, modifier)
            ChatLogic.Fx.PEEN -> SpriteRain(com.rocketgod.mayhem.R.drawable.adult_toy_rain, modifier)
            ChatLogic.Fx.FIRE -> FireRise(seq, modifier)
            ChatLogic.Fx.LAUGH -> LaughBounce(ChatFx.emoji, modifier)
            ChatLogic.Fx.SKULL -> SkullDrop(ChatFx.emoji, modifier)
            ChatLogic.Fx.EYES -> EyesPeek(modifier)
            ChatLogic.Fx.THUMBS -> ThumbsPop(ChatFx.emoji, modifier)
            ChatLogic.Fx.TARGET -> TargetLock(modifier)
            ChatLogic.Fx.FLYBY -> FlyBy(ChatFx.emoji, modifier)
            ChatLogic.Fx.BALLOONS -> Balloons(modifier)
            ChatLogic.Fx.SOUND -> SoundBars(ChatFx.emoji, modifier)
            ChatLogic.Fx.RADIATION -> RadiationGlow(modifier)
            ChatLogic.Fx.PIRATE -> SpriteRain(com.rocketgod.mayhem.R.drawable.rx_doubloon, modifier)
            else -> {}
        }
    }
}

/** ~1.6 s, 14 copies of the emoji floating up from the bottom with sway, fading. */
@Composable
private fun FloatUp(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1600, easing = LinearEasing)); done = true }
    if (done) return
    class Bit(val x: Float, val delay: Float, val sway: Float, val phase: Float, val size: Int, val rise: Float)
    val bits = remember { val r = java.util.Random(); List(14) { Bit(0.06f + r.nextFloat() * 0.88f, r.nextFloat() * 0.35f, 10f + r.nextFloat() * 18f, r.nextFloat() * 6.28f, 22 + r.nextInt(16), 0.55f + r.nextFloat() * 0.35f) } }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        val d = LocalDensity.current
        for (b in bits) {
            Text(emoji, fontSize = b.size.sp, modifier = Modifier.offset {
                val t = ((p.value - b.delay) / (1f - b.delay)).coerceIn(0f, 1f)
                val x = wPx * b.x + with(d) { b.sway.dp.toPx() } * kotlin.math.sin(b.phase + t * 9f)
                val y = hPx - hPx * b.rise * t
                IntOffset(x.roundToInt(), y.roundToInt())
            }.graphicsLayer {
                val t = ((p.value - b.delay) / (1f - b.delay)).coerceIn(0f, 1f)
                alpha = if (p.value < b.delay) 0f else (1f - t * t).coerceIn(0f, 1f)
            })
        }
    }
}

/** ~1.3 s, 3 alternations of a red glow top-left and a blue glow top-right. */
@Composable
private fun SirenFlash(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1300, easing = LinearEasing)); done = true }
    if (done) return
    Canvas(modifier.fillMaxSize()) {
        val t = p.value
        val phases = 6
        val phase = (t * phases).toInt().coerceAtMost(phases - 1)
        val a = kotlin.math.sin((t * phases - phase) * Math.PI).toFloat().coerceIn(0f, 1f)
        val red = phase % 2 == 0
        val c = if (red) Color(0xFFFF2828) else Color(0xFF285AFF)
        val center = if (red) Offset(0f, 0f) else Offset(size.width, 0f)
        drawRect(Brush.radialGradient(listOf(c.copy(alpha = 0.55f * a), Color.Transparent), center = center, radius = size.maxDimension * 0.6f))
    }
}

/** ~1.4 s, 24 small colored bits falling from the top with spin. */
@Composable
private fun Confetti(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1400, easing = LinearEasing)); done = true }
    if (done) return
    class Bit(val x: Float, val delay: Float, val drift: Float, val spin: Float, val color: Color, val w: Float, val fall: Float)
    val colors = listOf(Color(0xFFFF4D6D), Color(0xFFFFD54A), Color(0xFF00E5FF), Color(0xFF7FE9AD), Color(0xFFB44CFF), Color(0xFFFF8A3D))
    val bits = remember { val r = java.util.Random(); List(24) { Bit(r.nextFloat(), r.nextFloat() * 0.3f, (r.nextFloat() - 0.5f) * 60f, (r.nextFloat() - 0.5f) * 1080f, colors[it % colors.size], 5f + r.nextFloat() * 4f, 0.6f + r.nextFloat() * 0.4f) } }
    Canvas(modifier.fillMaxSize()) {
        for (b in bits) {
            val t = ((p.value - b.delay) / (1f - b.delay)).coerceIn(0f, 1f)
            if (p.value < b.delay) continue
            val x = size.width * b.x + b.drift.dp.toPx() * t
            val y = -20f + (size.height * b.fall) * t
            val w = b.w.dp.toPx(); val h = w * 0.5f
            rotate(b.spin * t, pivot = Offset(x, y)) {
                drawRect(b.color.copy(alpha = (1f - t * t * t).coerceIn(0f, 1f)), topLeft = Offset(x - w / 2, y - h / 2), size = Size(w, h))
            }
        }
    }
}

/** ~1.2 s, a 🚀 launching from the bottom center up and off the top, speeding up, with a wobble, a flickering flame and
 *  a short smoke trail. */
@Composable
private fun RocketLaunch(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1200, easing = LinearEasing)); done = true }
    if (done) return
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        val d = LocalDensity.current
        val boxPx = with(d) { 56.dp.toPx() }
        val wobblePx = with(d) { 7.dp.toPx() }
        val nozzlePx = boxPx * 0.38f
        fun posAt(s: Float): Offset {
            val e = 0.45f * s + 0.55f * s * s
            return Offset(wPx / 2f + wobblePx * kotlin.math.sin(s * 14f), hPx + boxPx - (hPx + 2f * boxPx) * e)
        }
        Canvas(Modifier.fillMaxSize()) {
            val t = p.value
            for (i in 1..12) {
                val s = t - i * 0.022f
                if (s < 0f) break
                val c = posAt(s); val k = i / 12f
                drawCircle(Color(0xFFB0B4BC).copy(alpha = 0.32f * (1f - k)), radius = (4f + 10f * k).dp.toPx(), center = Offset(c.x, c.y + nozzlePx))
            }
            val c = posAt(t)
            val flick = 0.85f + 0.15f * kotlin.math.sin(t * 90f)
            drawCircle(Color(0xFFFF8A3D).copy(alpha = 0.75f), radius = 9.dp.toPx() * flick, center = Offset(c.x, c.y + nozzlePx))
            drawCircle(Color(0xFFFFD54A).copy(alpha = 0.9f), radius = 5.dp.toPx() * flick, center = Offset(c.x, c.y + nozzlePx - 2.dp.toPx()))
        }
        Box(Modifier.offset { val c = posAt(p.value); IntOffset((c.x - boxPx / 2f).roundToInt(), (c.y - boxPx / 2f).roundToInt()) }
            .size(56.dp)
            // the emoji points up and to the right: turned 45 degrees so it flies straight up
            .graphicsLayer { rotationZ = -45f + 6f * kotlin.math.cos(p.value * 14f) }, contentAlignment = Alignment.Center) {
            Text("🚀", fontSize = 40.sp)
        }
    }
}

/** ~2 s, 22 copies of the emoji falling from the top at random sizes and speeds, tumbling, fading at the end. */
@Composable
private fun EmojiRain(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(2000, easing = LinearEasing)); done = true }
    if (done) return
    class Bit(val x: Float, val delay: Float, val speed: Float, val size: Int, val drift: Float, val spin: Float)
    val bits = remember { val r = java.util.Random(); List(22) { Bit(0.02f + r.nextFloat() * 0.86f, r.nextFloat() * 0.5f, 1.2f + r.nextFloat() * 0.9f, 24 + r.nextInt(20), (r.nextFloat() - 0.5f) * 0.1f, (r.nextFloat() - 0.5f) * 540f) } }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        val fade = (1f - (p.value - 0.82f) / 0.18f).coerceIn(0f, 1f)
        for (b in bits) {
            Text(emoji, fontSize = b.size.sp, modifier = Modifier.offset {
                val f = ((p.value - b.delay) * b.speed).coerceIn(0f, 1.2f)
                IntOffset(((b.x + b.drift * f) * wPx).roundToInt(), (-80f + (hPx + 160f) * f).roundToInt())
            }.graphicsLayer {
                val f = (p.value - b.delay) * b.speed
                alpha = if (f <= 0f || f >= 1.15f) 0f else fade
                rotationZ = b.spin * f.coerceIn(0f, 1f)
            })
        }
    }
}

/** ~700 ms, two quick soft white flashes and a jagged bolt with a fork drawn top to bottom, then fading. */
@Composable
private fun Lightning(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(700, easing = LinearEasing)); done = true }
    if (done) return
    val bolt = remember {
        val r = java.util.Random()
        var x = 0.3f + r.nextFloat() * 0.4f
        List(11) { i -> if (i > 0) x = (x + (r.nextFloat() - 0.5f) * 0.14f).coerceIn(0.08f, 0.92f); Offset(x, i / 10f) }
    }
    val fork = remember {
        val start = bolt[4]; val dir = if (java.util.Random().nextBoolean()) 1f else -1f
        listOf(start, Offset(start.x + dir * 0.07f, start.y + 0.08f), Offset(start.x + dir * 0.11f, start.y + 0.17f))
    }
    Canvas(modifier.fillMaxSize()) {
        val t = p.value
        fun bump(a: Float, b: Float): Float = if (t <= a || t >= b) 0f else kotlin.math.sin(Math.PI.toFloat() * (t - a) / (b - a))
        val f2 = bump(0.22f, 0.36f)
        val flash = maxOf(bump(0f, 0.14f), f2)
        if (flash > 0f) drawRect(Color.White.copy(alpha = 0.16f * flash))
        val reveal = (t / 0.18f).coerceIn(0f, 1f)
        val fade = if (t < 0.45f) 1f else (1f - (t - 0.45f) / 0.55f).coerceIn(0f, 1f)
        val boltA = fade * (if (f2 > 0f) 1f else 0.85f)
        if (boltA <= 0f) return@Canvas
        fun pathOf(pts: List<Offset>, upTo: Float): Path {
            val path = Path()
            val segs = pts.size - 1
            val reach = upTo * segs
            path.moveTo(pts[0].x * size.width, pts[0].y * size.height)
            for (i in 1..segs) {
                val a = pts[i - 1]; val b = pts[i]
                val k = (reach - (i - 1)).coerceIn(0f, 1f)
                if (k <= 0f) break
                path.lineTo((a.x + (b.x - a.x) * k) * size.width, (a.y + (b.y - a.y) * k) * size.height)
            }
            return path
        }
        val glow = Color(0xFFB9C8FF)
        val main = pathOf(bolt, reveal)
        drawPath(main, glow.copy(alpha = 0.22f * boltA), style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round))
        drawPath(main, Color.White.copy(alpha = 0.8f * boltA), style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
        val forkReveal = ((reveal - 0.4f) / 0.4f).coerceIn(0f, 1f)
        if (forkReveal > 0f) {
            val side = pathOf(fork, forkReveal)
            drawPath(side, glow.copy(alpha = 0.16f * boltA), style = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round))
            drawPath(side, Color.White.copy(alpha = 0.6f * boltA), style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

private fun lerpF(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/** 0 before [a], 1 after [b], linear between. */
private fun spanOf(t: Float, a: Float, b: Float): Float = ((t - a) / (b - a)).coerceIn(0f, 1f)

/** How long the fire plays, in ms (the iOS Fx seconds and the web effect match it). */
private const val FIRE_MS = 2400

/** ~2.4 s of fire along the bottom edge: an ignition flash, a flickering heat wash, two layers of procedural flame
 *  tongues (a darker, taller back row and a bright front row with a hot core) that surge, dance and sway, ~40 glowing
 *  embers shooting up with drift and curl, and ~10 🔥 rising through it. Over the last 0.6 s the flames sink back below
 *  the bottom edge and the wash fades while the embers drift out. Seeded by [seed], so a redraw never jumps. */
@Composable
private fun FireRise(seed: Long, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(FIRE_MS, easing = LinearEasing)); done = true }
    if (done) return
    val scene = remember(seed) { FireScene(seed) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        Canvas(Modifier.fillMaxSize()) { scene.draw(this, p.value * FIRE_MS / 1000f) }
        for (b in scene.emoji) {
            Text("🔥", fontSize = b.size.sp, modifier = Modifier.offset {
                val k = spanOf(p.value * FIRE_MS / 1000f, b.delay, b.delay + b.life)
                val x = wPx * b.x + b.swayPx * kotlin.math.sin(b.phase + k * 6f)
                IntOffset(x.roundToInt(), (hPx + 10f - (hPx * b.rise + 10f) * k).roundToInt())
            }.graphicsLayer {
                val t = p.value * FIRE_MS / 1000f
                val k = spanOf(t, b.delay, b.delay + b.life)
                val s = 1f + 0.12f * kotlin.math.sin(b.phase + t * b.rate)
                scaleX = s; scaleY = s
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                alpha = if (t < b.delay || k >= 1f) 0f else (if (k < 0.12f) k / 0.12f else if (k < 0.6f) 1f else 1f - (k - 0.6f) / 0.4f) *
                    (0.8f + 0.2f * kotlin.math.sin(b.phase * 3f + t * 31f))
            })
        }
    }
}

/** The fixed, seeded layout of one fire: tongue rows, embers and rising emoji. Only [draw] depends on the time. */
private class FireScene(seed: Long) {
    class Tongue(val x: Float, val jitter: Float, val wide: Float, val peak: Float, val f1: Float, val p1: Float,
                 val f2: Float, val p2: Float, val fs: Float, val ps: Float, val sway: Float)
    class Ember(val x: Float, val y: Float, val born: Float, val life: Float, val rise: Float, val drift: Float,
                val curl: Float, val curlF: Float, val phase: Float, val size: Float, val color: Color)
    class Bit(val x: Float, val delay: Float, val life: Float, val rise: Float, val size: Int, val phase: Float,
              val rate: Float, val swayPx: Float)

    private val r = java.util.Random(seed * 7919L + 17L)
    private fun rf(lo: Float, hi: Float) = lo + (hi - lo) * r.nextFloat()

    private fun row(n: Int, off: Float, peakLo: Float, peakHi: Float, wideLo: Float, wideHi: Float) = List(n) { i ->
        Tongue((i + off) / n, rf(-0.15f, 0.15f), rf(wideLo, wideHi), rf(peakLo, peakHi), rf(6f, 10f), rf(0f, 6.28f),
            rf(13f, 21f), rf(0f, 6.28f), rf(3f, 6f), rf(0f, 6.28f), rf(0.25f, 0.5f))
    }

    val back = row(14, 0f, 0.42f, 0.52f, 1.8f, 2.2f)
    val front = row(14, 0.5f, 0.35f, 0.45f, 1.5f, 1.9f)
    val embers = List(40) {
        val born = rf(0.06f, 1.56f)
        Ember(rf(0.02f, 0.98f), rf(0f, 0.18f), born, minOf(rf(0.7f, 1.2f), 2.38f - born), rf(0.3f, 0.85f), rf(-0.1f, 0.1f),
            rf(6f, 18f), rf(4f, 9f), rf(0f, 6.28f), rf(2.2f, 4.2f), lerp(Color(0xFFFFD23A), Color(0xFFFF6A00), r.nextFloat()))
    }
    val emoji = List(10) { Bit(rf(0.04f, 0.88f), rf(0.1f, 0.9f), rf(1.1f, 1.4f), rf(0.5f, 0.75f), 24 + r.nextInt(21),
        rf(0f, 6.28f), rf(30f, 45f), rf(6f, 16f)) }

    private val frontStops = arrayOf(0f to Color(0xFFFFF2B8), 0.18f to Color(0xFFFFD84A), 0.45f to Color(0xFFFF9A1F),
        0.75f to Color(0xFFE8420C), 0.92f to Color(0xD9B0150A), 1f to Color(0x33A0100A))
    private val backStops = arrayOf(0f to Color(0xFFFFB347), 0.4f to Color(0xFFF0620F), 0.75f to Color(0xFFB8230A),
        1f to Color(0x22700A05))
    private val coreStops = arrayOf(0f to Color(0xCCFFFBE0), 0.45f to Color(0x99FFE48A), 1f to Color(0x00FFC030))

    /** Draws the fire at [t] seconds since it started. */
    fun draw(ds: DrawScope, t: Float) = with(ds) {
        val w = size.width; val h = size.height
        val grow = spanOf(t, 0.02f, 0.5f).let { s -> 1f - (1f - s) * (1f - s) * (1f - s) + 0.15f * kotlin.math.sin(Math.PI.toFloat() * s) }
        val sink = spanOf(t, 1.8f, 2.4f).let { s -> s * s * (3f - 2f * s) }
        // heat wash: deep red/orange from the bottom edge, gone by 60% height, with a fast flicker
        val flick = 0.82f + 0.1f * kotlin.math.sin(t * 37f) + 0.08f * kotlin.math.sin(t * 23f + 1.3f)
        val wash = spanOf(t, 0f, 0.15f) * (1f - spanOf(t, 1.8f, 2.4f)) * flick
        if (wash > 0f) drawRect(Brush.verticalGradient(0f to Color(0xFFE63C0A).copy(alpha = 0.5f * wash),
            0.4f to Color(0xFFFF6414).copy(alpha = 0.28f * wash), 1f to Color.Transparent, startY = h, endY = h * 0.4f))
        // ignition flash: a yellow-white burst along the bottom edge that settles into the wash
        val flash = if (t < 0.05f) t / 0.05f else kotlin.math.exp(-(t - 0.05f) / 0.08f)
        if (flash > 0.01f) {
            drawRect(Brush.verticalGradient(0f to Color(0xFFFFF6D0).copy(alpha = 0.85f * flash), 1f to Color.Transparent,
                startY = h, endY = h * 0.65f))
            drawRect(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.5f * flash), Color.Transparent),
                center = Offset(w / 2f, h), radius = w * 0.75f))
        }
        val env = grow * (1f - sink)
        val base = h + 4.dp.toPx() + sink * h * 0.12f
        if (env > 0f) {
            tongues(back, t, w, h, base, env * 1.0f, backStops, 0.85f, false)
            tongues(front, t, w, h, base, env, frontStops, 0.95f, false)
            tongues(front, t, w, h, base, env * 0.5f, coreStops, 0.8f, true)
        }
        embers(t, w, h)
    }

    private fun DrawScope.tongues(row: List<Tongue>, t: Float, w: Float, h: Float, base: Float, env: Float,
                                  stops: Array<Pair<Float, Color>>, alpha: Float, core: Boolean) {
        val step = w / row.size
        for (g in row) {
            val dance = 0.72f + 0.17f * kotlin.math.sin(t * g.f1 + g.p1) + 0.11f * kotlin.math.sin(t * g.f2 + g.p2)
            val fh = h * g.peak * dance * env
            if (fh < 1f) continue
            val cx = (g.x + g.jitter / row.size) * w
            val half = step * g.wide * (if (core) 0.3f else 0.5f)
            val sway = step * g.sway * kotlin.math.sin(t * g.fs + g.ps) * (if (core) 0.8f else 1f)
            drawPath(flamePath(cx, base, half, fh, sway), Brush.verticalGradient(*stops, startY = base, endY = base - fh),
                alpha = alpha, blendMode = if (core) BlendMode.Plus else BlendMode.SrcOver)
        }
    }

    private fun DrawScope.embers(t: Float, w: Float, h: Float) {
        val u = 1.dp.toPx()
        for (e in embers) {
            if (t < e.born) continue
            val k = (t - e.born) / e.life
            if (k >= 1f) continue
            val ease = 1f - (1f - k) * (1f - k)
            val x = e.x * w + e.drift * w * k + e.curl * u * kotlin.math.sin(k * e.curlF + e.phase) * k
            val y = h * (1f - e.y) - h * e.rise * ease
            val rad = e.size * u * (1f - 0.65f * k)
            val a = (1f - k) * (0.75f + 0.25f * kotlin.math.sin(t * 40f + e.phase))
            val c = Offset(x, y)
            // a soft glow (a gradient, so no hard rings), then the hot speck
            drawCircle(Brush.radialGradient(0f to e.color.copy(alpha = 0.7f * a), 0.35f to e.color.copy(alpha = 0.28f * a),
                1f to Color.Transparent, center = c, radius = rad * 4.5f), rad * 4.5f, c, blendMode = BlendMode.Plus)
            drawCircle(lerp(Color(0xFFFFF6D0), e.color, 0.35f), rad, c, alpha = a)
        }
    }
}

/** A flame tongue: a teardrop standing on [base], [half] wide each side, [fh] tall, its tip leaning by [sway]. */
private fun flamePath(cx: Float, base: Float, half: Float, fh: Float, sway: Float): Path = Path().apply {
    val tipX = cx + sway; val tipY = base - fh
    moveTo(cx - half, base)
    cubicTo(cx - half * 1.3f, base - fh * 0.45f, cx + sway * 0.6f - half * 0.55f, base - fh * 0.8f, tipX, tipY)
    cubicTo(cx + sway * 0.6f + half * 0.55f, base - fh * 0.8f, cx + half * 1.3f, base - fh * 0.45f, cx + half, base)
    close()
}

/** ~1.6 s, 7 copies of the emoji hopping in from the bottom across the screen (2 hops each), wobbling, fading at the end. */
@Composable
private fun LaughBounce(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1600, easing = LinearEasing)); done = true }
    if (done) return
    class Bit(val x0: Float, val dx: Float, val delay: Float, val size: Int, val hop: Float, val ground: Float, val phase: Float)
    val bits = remember {
        val r = java.util.Random()
        // staggered starts, all heading right, so they spread across the screen instead of piling up
        List(7) {
            Bit(-0.15f + it * 0.1f + r.nextFloat() * 0.06f, 0.45f + r.nextFloat() * 0.15f, r.nextFloat() * 0.2f, 34 + r.nextInt(17),
                0.22f + r.nextFloat() * 0.2f, 0.78f + r.nextFloat() * 0.1f, r.nextFloat() * 6.28f)
        }
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        for (b in bits) {
            Text(emoji, fontSize = b.size.sp, modifier = Modifier.offset {
                val t = spanOf(p.value, b.delay, 1f)
                val hops = t * 2f
                val u = if (hops >= 2f) 1f else hops - kotlin.math.floor(hops)
                val from = if (hops < 1f) hPx * 1.05f else hPx * b.ground
                val base = lerpF(from, hPx * b.ground, u)
                val y = base - hPx * b.hop * 4f * u * (1f - u)
                IntOffset(((b.x0 + b.dx * t) * wPx).roundToInt(), y.roundToInt())
            }.graphicsLayer {
                val t = spanOf(p.value, b.delay, 1f)
                rotationZ = 15f * kotlin.math.sin(b.phase + t * 18f)
                alpha = if (p.value < b.delay) 0f else 1f - spanOf(t, 0.8f, 1f)
            })
        }
    }
}

/** ~1.4 s, the screen dims while one big emoji scales in at the center (with a slight overshoot), holds, then drops off. */
@Composable
private fun SkullDrop(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1400, easing = LinearEasing)); done = true }
    if (done) return
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val hPx = constraints.maxHeight.toFloat()
        Canvas(Modifier.fillMaxSize()) {
            val t = p.value
            val a = 0.35f * spanOf(t, 0f, 0.15f) * (1f - spanOf(t, 0.65f, 1f))
            if (a > 0f) drawRect(Color.Black.copy(alpha = a))
        }
        Text(emoji, fontSize = 120.sp, modifier = Modifier.graphicsLayer {
            val t = p.value
            val u = spanOf(t, 0f, 0.3f)
            // ease out back: 0.6 to 1.0 with a slight overshoot
            val c1 = 1.70158f; val c3 = c1 + 1f; val v = u - 1f
            val back = 1f + c3 * v * v * v + c1 * v * v
            val s = lerpF(0.6f, 1f, back)
            scaleX = s; scaleY = s
            alpha = spanOf(t, 0f, 0.2f)
            val drop = spanOf(t, 0.62f, 1f)
            translationY = hPx * 0.75f * drop * drop
        })
    }
}

/** ~1.6 s, a big 👀 slides in from the left edge, pauses, shakes 3 times, then slides back out the left edge. */
@Composable
private fun EyesPeek(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1600, easing = LinearEasing)); done = true }
    if (done) return
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        val d = LocalDensity.current
        val boxPx = with(d) { 130.dp.toPx() }
        val jitterPx = with(d) { 7.dp.toPx() }
        Box(Modifier.offset {
            val t = p.value
            val shown = wPx * 0.2f - boxPx / 2f
            val hidden = -boxPx
            val inE = 1f - (1f - spanOf(t, 0f, 0.22f)).let { it * it }
            val outE = spanOf(t, 0.75f, 1f).let { it * it }
            val shake = spanOf(t, 0.4f, 0.6f)
            val jx = if (shake > 0f && shake < 1f) jitterPx * kotlin.math.sin(shake * 3f * 2f * Math.PI.toFloat()) else 0f
            val x = lerpF(hidden, shown, inE) + (hidden - shown) * outE + jx
            IntOffset(x.roundToInt(), (hPx / 2f - boxPx / 2f).roundToInt())
        }.size(130.dp), contentAlignment = Alignment.Center) {
            Text("👀", fontSize = 90.sp)
        }
    }
}

/** ~1.2 s, the emoji pops at the center (0 to 1.25 to 1.0) over 12 accent rays bursting outward, then fades. */
@Composable
private fun ThumbsPop(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1200, easing = LinearEasing)); done = true }
    if (done) return
    val accent = Palette.accent
    val angles = remember { val r = java.util.Random(); List(12) { (it * 30f + (r.nextFloat() - 0.5f) * 10f) * Math.PI.toFloat() / 180f } }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val e = spanOf(p.value, 0.1f, 0.6f)
            if (e <= 0f || e >= 1f) return@Canvas
            val ease = 1f - (1f - e) * (1f - e)
            val c = Offset(size.width / 2f, size.height / 2f)
            val inner = (50f + 90f * ease).dp.toPx(); val len = (26f * (1f - 0.5f * ease)).dp.toPx()
            for (a in angles) {
                val dx = kotlin.math.cos(a); val dy = kotlin.math.sin(a)
                drawLine(accent.copy(alpha = 1f - e), Offset(c.x + dx * inner, c.y + dy * inner), Offset(c.x + dx * (inner + len), c.y + dy * (inner + len)),
                    4.dp.toPx(), StrokeCap.Round)
            }
        }
        Text(emoji, fontSize = 110.sp, modifier = Modifier.graphicsLayer {
            val t = p.value
            val s = when {
                t < 0.22f -> 1.25f * (t / 0.22f)
                t < 0.38f -> lerpF(1.25f, 1f, (t - 0.22f) / 0.16f)
                else -> 1f
            }
            scaleX = s; scaleY = s
            alpha = 1f - spanOf(t, 0.72f, 1f)
        })
    }
}

/** ~1.2 s, three red rings shrink onto the center 120 ms apart, then a white flash and a 🎯 pop there, fading. */
@Composable
private fun TargetLock(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1200, easing = LinearEasing)); done = true }
    if (done) return
    val red = Color(0xFFFF4D4D)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val ms = p.value * 1200f
            val c = Offset(size.width / 2f, size.height / 2f)
            val full = kotlin.math.hypot(size.width / 2f, size.height / 2f)
            for (i in 0 until 3) {
                val t = (ms - i * 120f) / 480f
                if (t <= 0f || t >= 1f) continue
                val e = t * t
                drawCircle(red.copy(alpha = 0.9f * (1f - 0.6f * t)), radius = lerpF(full, 6.dp.toPx(), e), center = c, style = Stroke(width = 3.dp.toPx()))
            }
            val f = (ms - 720f) / 360f
            if (f > 0f && f < 1f) drawCircle(Color.White.copy(alpha = 0.6f * (1f - f)), radius = 40.dp.toPx(), center = c)
        }
        Text("🎯", fontSize = 64.sp, modifier = Modifier.graphicsLayer {
            val u = spanOf(p.value, 0.6f, 0.72f)
            val s = if (u < 0.7f) 1.2f * (u / 0.7f) else lerpF(1.2f, 1f, (u - 0.7f) / 0.3f)
            scaleX = s; scaleY = s
            alpha = if (p.value < 0.6f) 0f else 1f - spanOf(p.value, 0.85f, 1f)
        })
    }
}

/** ~1.6 s, the emoji flies left to right along a gentle wave at about 35% height, a faint trail of 6 dots behind it. */
@Composable
private fun FlyBy(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1600, easing = LinearEasing)); done = true }
    if (done) return
    val dotColor = Palette.muted
    val ufo = emoji.startsWith("🛸")
    val plane = emoji.startsWith("✈")
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        val d = LocalDensity.current
        val boxPx = with(d) { 72.dp.toPx() }
        val ampPx = with(d) { 20.dp.toPx() }
        fun posAt(s: Float): Offset = Offset(-boxPx + (wPx + 2f * boxPx) * s, hPx * 0.35f + ampPx * kotlin.math.sin(s * 3f * Math.PI.toFloat()))
        Canvas(Modifier.fillMaxSize()) {
            for (i in 1..6) {
                val s = p.value - i * 0.025f
                if (s < 0f) break
                val c = posAt(s)
                drawCircle(dotColor.copy(alpha = 0.45f * (1f - i / 7f)), radius = (5f - i * 0.5f).dp.toPx(), center = Offset(c.x - boxPx * 0.3f, c.y))
            }
        }
        Box(Modifier.offset { val c = posAt(p.value); IntOffset((c.x - boxPx / 2f).roundToInt(), (c.y - boxPx / 2f).roundToInt()) }
            .size(72.dp)
            .graphicsLayer {
                rotationZ = when {
                    ufo -> 10f * kotlin.math.sin(p.value * 20f)
                    // the emoji points up and to the right: turned so the nose is just above level
                    plane -> 35f
                    else -> 0f
                }
            }, contentAlignment = Alignment.Center) {
            Text(emoji, fontSize = 56.sp)
        }
    }
}

/** ~2 s, 9 🎈 floating up from below the bottom edge with a slow sway and tilt, off the top. */
@Composable
private fun Balloons(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(2000, easing = LinearEasing)); done = true }
    if (done) return
    class Bit(val x: Float, val delay: Float, val size: Int, val sway: Float, val phase: Float)
    val bits = remember { val r = java.util.Random(); List(9) { Bit(0.03f + r.nextFloat() * 0.85f, r.nextFloat() * 0.3f, 30 + r.nextInt(21), 12f + r.nextFloat() * 14f, r.nextFloat() * 6.28f) } }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat(); val hPx = constraints.maxHeight.toFloat()
        val d = LocalDensity.current
        for (b in bits) {
            Text("🎈", fontSize = b.size.sp, modifier = Modifier.offset {
                val t = spanOf(p.value, b.delay, 1f)
                val sizePx = with(d) { (b.size * 1.6f).dp.toPx() }
                val x = wPx * b.x + with(d) { b.sway.dp.toPx() } * kotlin.math.sin(b.phase + t * 5f)
                IntOffset(x.roundToInt(), lerpF(hPx + sizePx * 0.2f, -sizePx, t).roundToInt())
            }.graphicsLayer {
                rotationZ = 8f * kotlin.math.sin(b.phase + spanOf(p.value, b.delay, 1f) * 5f + 1.2f)
                alpha = if (p.value < b.delay) 0f else 1f
            })
        }
    }
}

/** ~1.4 s, 16 accent equalizer bars bouncing along the bottom edge, settling to zero, with the emoji pulsing above them. */
@Composable
private fun SoundBars(emoji: String, modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1400, easing = LinearEasing)); done = true }
    if (done) return
    val accent = Palette.accent
    // per bar: 0, 5 random heights, 0 (fractions of the 25% band)
    val keys = remember { val r = java.util.Random(); List(16) { List(7) { k -> if (k == 0 || k == 6) 0f else 0.25f + r.nextFloat() * 0.75f } } }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val hPx = constraints.maxHeight.toFloat()
        val d = LocalDensity.current
        Canvas(Modifier.fillMaxSize()) {
            val u = p.value * 6f
            val i = u.toInt().coerceAtMost(5); val f = u - i
            val sm = f * f * (3f - 2f * f)
            val slot = size.width / 16f; val bw = size.width / 24f
            for (b in 0 until 16) {
                val h = size.height * 0.25f * lerpF(keys[b][i], keys[b][i + 1], sm)
                if (h < 1f) continue
                drawRoundRect(accent.copy(alpha = 0.85f), topLeft = Offset(slot * b + (slot - bw) / 2f, size.height - h),
                    size = Size(bw, h + bw), cornerRadius = androidx.compose.ui.geometry.CornerRadius(bw / 2f, bw / 2f))
            }
        }
        val boxPx = with(d) { 64.dp.toPx() }
        Box(Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -(hPx * 0.25f + boxPx * 0.1f).roundToInt()) }.size(64.dp)
            .graphicsLayer {
                val t = p.value
                val s = 1f + 0.15f * kotlin.math.abs(kotlin.math.sin(t * 6f * Math.PI.toFloat()))
                scaleX = s; scaleY = s
                alpha = spanOf(t, 0f, 0.1f) * (1f - spanOf(t, 0.8f, 1f))
            }, contentAlignment = Alignment.Center) {
            Text(emoji, fontSize = 48.sp)
        }
    }
}

/** ~1.6 s, a green glow pulsing twice from the center while 16 small green bubbles rise from the bottom with sway, fading. */
@Composable
private fun RadiationGlow(modifier: Modifier) {
    val p = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(1600, easing = LinearEasing)); done = true }
    if (done) return
    val green = Color(0xFF39FF6A)
    class Bit(val x: Float, val delay: Float, val r: Float, val sway: Float, val phase: Float, val rise: Float)
    val bits = remember { val r = java.util.Random(); List(16) { Bit(0.04f + r.nextFloat() * 0.92f, r.nextFloat() * 0.4f, 4f + r.nextFloat() * 6f, 8f + r.nextFloat() * 14f, r.nextFloat() * 6.28f, 0.45f + r.nextFloat() * 0.4f) } }
    Canvas(modifier.fillMaxSize()) {
        val t = p.value
        val pulse = kotlin.math.sin(Math.PI.toFloat() * ((t * 2f) % 1f)).coerceIn(0f, 1f)
        if (pulse > 0f) drawRect(Brush.radialGradient(listOf(green.copy(alpha = 0.3f * pulse), Color.Transparent),
            center = Offset(size.width / 2f, size.height / 2f), radius = size.maxDimension * 0.55f))
        for (b in bits) {
            if (t < b.delay) continue
            val u = spanOf(t, b.delay, 1f)
            val x = size.width * b.x + b.sway.dp.toPx() * kotlin.math.sin(b.phase + u * 8f)
            val y = size.height + b.r.dp.toPx() - size.height * b.rise * u
            drawCircle(green.copy(alpha = 0.6f * (1f - u * u)), radius = b.r.dp.toPx(), center = Offset(x, y))
        }
    }
}

// ---------------------------------------------------------------- WHO REACTED

/** One section per emoji (big emoji and count), then the names: "You" for you, "someone" for a uid with no name. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhoReactedSheet(reacts: Map<String, Set<String>>, me: String, table: EmojiStore.Loaded?, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { ReactSprites.ensure(ctx) }
    LaunchedEffect(reacts) { Chat.ensureNames(reacts.values.flatten().toSet() - me) }
    val names by Chat.userNames.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Palette.surface,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Palette.line) }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("WHO REACTED", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp)
            ReactSprites.loaded   // read, so the list redraws once the pictures' catalog lands
            val shown = reacts.filter { (k, v) -> v.isNotEmpty() && reactShown(k, table) }
            if (shown.isEmpty()) Text("No reactions yet", color = Palette.muted, fontFamily = Mono, fontSize = 13.sp)
            for ((k, uids) in shown) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.panel).border(1.dp, Palette.line, RoundedCornerShape(12.dp)).padding(12.dp),
                    verticalAlignment = Alignment.Top) {
                    ReactGlyph(k, reactEmoji(k, table) ?: "", 30, spriteDp = 36.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("${uids.size}", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        Text(ChatLogic.whoReacted(uids, me, names).joinToString(", "), color = Palette.ink, fontFamily = Mono, fontSize = 14.sp, lineHeight = 19.sp)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- OWNER / MOD

val RoleGoldLight = Color(0xFFFFD54A)
val RoleGold = Color(0xFFFFB300)
val RoleCyan = Color(0xFF00E5FF)
val RoleViolet = Color(0xFFB44CFF)

/** The 2 dp ring around an owner's or a mod's avatar, null for everyone else. */
fun roleRing(owner: Boolean, mod: Boolean): Brush? = when {
    owner -> Brush.linearGradient(listOf(RoleGoldLight, RoleGold))
    mod -> Brush.linearGradient(listOf(RoleCyan, RoleViolet))
    else -> null
}

/**
 * OWNER: a gold capsule with a crown and dark text. MOD: an electric cyan to violet capsule with a shield, white text and
 * a 1 dp glow. Bold 9 caps, tracking 1, ~16 tall; a slow light sweep every ~4 s (the MOD's 2 s later). Static with
 * reduce motion.
 */
@Composable
fun RoleBadge(owner: Boolean) {
    val shape = RoundedCornerShape(50)
    val fill = if (owner) Brush.linearGradient(listOf(RoleGoldLight, RoleGold)) else Brush.linearGradient(listOf(RoleCyan, RoleViolet))
    val ink = if (owner) Color(0xFF2A1A00) else Color.White
    val reduce = Motion.reduced
    val sweep = if (reduce) null else rememberInfiniteTransition(label = "roleSweep")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(4000, easing = LinearEasing), RepeatMode.Restart), label = "roleSweepPhase")
    val off = if (owner) 0f else 0.5f
    Row(Modifier.height(16.dp)
        .then(if (!owner) Modifier.shadow(2.dp, shape, clip = false, ambientColor = RoleCyan, spotColor = RoleViolet) else Modifier)
        .clip(shape).background(fill, shape)
        .then(if (!owner) Modifier.border(1.dp, Brush.linearGradient(listOf(RoleCyan, RoleViolet)), shape) else Modifier)
        .drawWithContent {
            drawContent()
            val v = sweep?.value ?: return@drawWithContent
            val phase = (v + off) % 1f
            if (phase < 0.3f) {
                val x = -size.width * 0.5f + (phase / 0.3f) * size.width * 2f
                drawRect(Brush.linearGradient(0f to Color.Transparent, 0.5f to Color.White.copy(alpha = 0.6f), 1f to Color.Transparent,
                    start = Offset(x, 0f), end = Offset(x + size.width * 0.45f, size.height)))
            }
        }
        .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (owner) CrownGlyph(ink, 10.dp) else ShieldGlyph(ink, 10.dp)
        Spacer(Modifier.width(3.dp))
        Text(if (owner) "OWNER" else "MOD", color = ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 9.sp, letterSpacing = 1.sp, softWrap = false)
    }
}

@Composable
private fun CrownGlyph(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width; val h = this.size.height
        drawPath(Path().apply {
            moveTo(w * 0.08f, h * 0.82f); lineTo(w * 0.04f, h * 0.28f); lineTo(w * 0.30f, h * 0.52f)
            lineTo(w * 0.50f, h * 0.14f); lineTo(w * 0.70f, h * 0.52f); lineTo(w * 0.96f, h * 0.28f)
            lineTo(w * 0.92f, h * 0.82f); close()
        }, color)
    }
}

@Composable
private fun ShieldGlyph(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width; val h = this.size.height
        drawPath(Path().apply {
            moveTo(w * 0.5f, h * 0.04f); lineTo(w * 0.92f, h * 0.2f); lineTo(w * 0.88f, h * 0.55f)
            cubicTo(w * 0.82f, h * 0.78f, w * 0.66f, h * 0.9f, w * 0.5f, h * 0.98f)
            cubicTo(w * 0.34f, h * 0.9f, w * 0.18f, h * 0.78f, w * 0.12f, h * 0.55f)
            lineTo(w * 0.08f, h * 0.2f); close()
        }, color)
    }
}

// ---------------------------------------------------------------- message list pieces

/** Day divider: centered, muted, 11 bold, letter-spaced, thin rules on both sides. */
@Composable
fun DayDivider(label: String) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(Palette.line))
        Spacer(Modifier.width(10.dp))
        Text(label, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp, softWrap = false)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).height(1.dp).background(Palette.line))
    }
}

/** The round 40 accent jump-to-latest button, with a count of messages that arrived since you scrolled up. */
@Composable
fun JumpButton(unseen: Int, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.size(48.dp)) {
        Box(Modifier.align(Alignment.Center).size(40.dp).shadow(6.dp, CircleShape).clip(CircleShape).background(Palette.accent).clickable { onClick() },
            contentAlignment = Alignment.Center) {
            val ink = inkOn(Palette.accent)
            Canvas(Modifier.size(18.dp)) {
                val w = size.width; val sw = 2.2.dp.toPx()
                drawLine(ink, Offset(w / 2, w * 0.1f), Offset(w / 2, w * 0.88f), sw, StrokeCap.Round)
                drawLine(ink, Offset(w * 0.18f, w * 0.56f), Offset(w / 2, w * 0.88f), sw, StrokeCap.Round)
                drawLine(ink, Offset(w * 0.82f, w * 0.56f), Offset(w / 2, w * 0.88f), sw, StrokeCap.Round)
            }
        }
        if (unseen > 0) Text(if (unseen > 99) "99+" else "$unseen", color = Color.White, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 10.sp, softWrap = false,
            modifier = Modifier.align(Alignment.TopEnd).heightIn(min = 18.dp).clip(RoundedCornerShape(9.dp)).background(Palette.danger).padding(horizontal = 5.dp, vertical = 1.dp))
    }
}
