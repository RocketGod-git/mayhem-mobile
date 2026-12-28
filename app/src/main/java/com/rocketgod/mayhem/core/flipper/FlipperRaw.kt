package com.rocketgod.mayhem.core.flipper

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/**
 * Turns the Flipper Zero's `subghz rx_raw` text stream into pulse intervals and capture frames (the web's FlipperRaw,
 * line for line). After "Listening at <hz>. Press CTRL+C to stop" the Flipper prints space separated SIGNED integers,
 * each one level interval in microseconds (+N carrier for N us, -N no carrier), strictly alternating, with very large
 * values for the idle time between transmissions. Only explicitly signed integers count, so the "Listening at" line, the
 * ">: " prompt and "Packets received N" fall out on their own. A token cut in half at the end of one serial chunk is
 * held until the next. The Mayhem TPP companion app on the Flipper streams the same tokens plus "r<dBm>" (RSSI every
 * 100 ms), which go to [onRssi], and "v<base64>" (its screen, 4 frames a second), which goes to [onScreen].
 *
 * [onInterval] gets every interval in order (long ones clipped): that is what the decoders run on, exactly as the radio
 * heard it, because car keys carry internal gaps up to ~80 ms and any frame split would cut some of them in two.
 * [onFrame] gets capture frames (for save and Analyze), cut at any interval of [GAP_US] or more.
 */
class FlipperRaw(
    private val onFrame: (IntArray) -> Unit,
    private val onInterval: ((Int) -> Unit)? = null,
    private val onRssi: ((Int) -> Unit)? = null,
    private val onScreen: ((ByteArray) -> Unit)? = null,
) {
    private var tail = ""
    private val frame = ArrayList<Int>()
    /** The frequency the radio reports it actually tuned to, from the "Listening at" line, or 0. */
    @Volatile var tunedHz = 0L
        private set

    fun feed(text: String) {
        val s = (tail + text).replace(ANSI, "")
        LISTEN.find(s)?.let { tunedHz = it.groupValues[1].toLongOrNull() ?: tunedHz }
        // the last token is only complete once whitespace follows it
        var cut = -1
        for (i in s.indices.reversed()) if (s[i].isWhitespace()) { cut = i; break }
        val done = if (cut >= 0) s.substring(0, cut) else ""
        tail = if (cut >= 0) s.substring(cut + 1) else s
        if (tail.length > (if (tail.startsWith("v")) 1400 else 32)) tail = ""   // never a token: drop it rather than grow
        for (tok in done.split(WS)) token(tok)
    }

    /** End of a receive (Ctrl-C): the held token and the open frame are complete now. */
    fun flush() {
        val t = tail.replace(ANSI, "").trim(); tail = ""
        token(t)
        emit()
    }

    private fun token(tok: String) {
        if (tok.length > 1000 && tok[0] == 'v') { runCatching { android.util.Base64.decode(tok.substring(1), android.util.Base64.DEFAULT) }.getOrNull()?.takeIf { it.size == 1024 }?.let { onScreen?.invoke(it) }; return }
        if (tok.length >= 2 && tok[0] == 'r') { tok.substring(1).toIntOrNull()?.let { onRssi?.invoke(it) }; return }
        if (tok.length < 2 || (tok[0] != '+' && tok[0] != '-')) return
        for (i in 1 until tok.length) if (!tok[i].isDigit()) return
        val v = tok.toLongOrNull() ?: return
        if (v == 0L) return
        val clipped = (v.sign * min(abs(v), CLIP_US.toLong())).toInt()
        onInterval?.invoke(clipped)
        if (abs(v) >= GAP_US) { emit(); return }
        if (frame.isEmpty() && v < 0) return      // a frame starts on a mark
        frame.add(v.toInt())
        if (frame.size >= MAX_PULSES) emit()
    }

    private fun emit() {
        if (frame.isNotEmpty() && frame[frame.size - 1] < 0) frame.removeAt(frame.size - 1)   // the trailing gap is idle time
        if (frame.size >= MIN_PULSES) onFrame(frame.toIntArray())
        frame.clear()
    }

    companion object {
        /** A capture frame ends at any interval this long; the decoders reset their burst state here too. */
        const val GAP_US = 100_000
        /** The stream's idle values run to ~1e9 us; a decoder only needs to know it was long. */
        const val CLIP_US = 1_000_000
        /** Shorter frames are squelch noise, not a remote. A 24-bit fixed code is about 50 intervals. */
        const val MIN_PULSES = 24
        /** A frame that never sees a long interval is cut here, so a noisy band cannot build an endless frame. */
        const val MAX_PULSES = 16384
        private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
        private val LISTEN = Regex("Listening at (\\d+)")
        private val WS = Regex("\\s+")
    }
}
