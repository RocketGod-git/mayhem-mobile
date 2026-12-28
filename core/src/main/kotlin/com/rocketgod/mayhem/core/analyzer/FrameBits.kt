package com.rocketgod.mayhem.core.analyzer

/**
 * The frame a card shows and protocols are matched on: the longest one that carries information. A key that sends an
 * all-ones wake-up frame between its data frames would otherwise show the wake-up (FFFF…) whenever it is a bit longer.
 * Twin of the web app's bestOf().
 */
fun bestFrame(frames: List<Frame>): String {
    // of the frames that carry data, the one most of them agree with (a remote repeats one code; the first copy often
    // picks up a stray leading bit), the longer on a tie
    val pool = frames.map { it.bits }.filter { informative(it) }.ifEmpty { frames.map { it.bits } }
    var best = ""; var bestN = -1
    for (f in pool) { val n = pool.count { it == f }; if (n > bestN || (n == bestN && f.length > best.length)) { best = f; bestN = n } }
    return best
}

/**
 * Whether a frame carries data: it changes at least every 16 bits on average, and is not one short pattern over and
 * over (a wake-up preamble: 1010…, 1100…), which repeats with a period of 8 bits or less across 90% of it.
 */
fun informative(bits: String): Boolean {
    var t = 0
    for (i in 1 until bits.length) if (bits[i] != bits[i - 1]) t++
    if (t < maxOf(2.0, bits.length / 16.0)) return false
    for (p in 1..minOf(8, bits.length - 1)) {
        var same = 0
        for (i in p until bits.length) if (bits[i] == bits[i - p]) same++
        if (same >= 0.9 * (bits.length - p)) return false
    }
    return true
}
