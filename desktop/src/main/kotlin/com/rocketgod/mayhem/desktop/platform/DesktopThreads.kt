package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.platform.Threads

/**
 * The thread priorities the shared core's DSP threads ask for. The JVM's own 1..10 scale is the only lever here, so
 * the mapping is best-effort: what matters is that the radio worker runs ahead of the channel workers.
 */
class DesktopThreads : Threads {
    /** The radio worker: as high as an ordinary thread goes. */
    override fun audioThread() {
        runCatching { Thread.currentThread().priority = Thread.NORM_PRIORITY + 2 }
    }

    /** For the threads that must not miss a buffer (the network radio's). */
    override fun urgentAudioThread() {
        runCatching { Thread.currentThread().priority = Thread.MAX_PRIORITY }
    }

    override fun maxPriorityThread() {
        runCatching { Thread.currentThread().priority = Thread.MAX_PRIORITY }
    }

    /** Linux-style nice (-20 most urgent .. 19 least) mapped onto the JVM's inverted 1..10 scale. */
    override fun nice(n: Int) {
        runCatching {
            val clamped = n.coerceIn(-20, 19)
            val span = Thread.MAX_PRIORITY - Thread.MIN_PRIORITY
            val priority = Thread.MAX_PRIORITY - (clamped + 20) * span / 39
            Thread.currentThread().priority = priority.coerceIn(Thread.MIN_PRIORITY, Thread.MAX_PRIORITY)
        }
    }
}
