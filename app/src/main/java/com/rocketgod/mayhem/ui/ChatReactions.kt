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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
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
 *  a picture ([SpriteRain]), like Wardrive Go's TPP skull and peen. */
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
