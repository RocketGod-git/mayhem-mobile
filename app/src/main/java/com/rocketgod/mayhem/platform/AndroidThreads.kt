package com.rocketgod.mayhem.platform

import android.os.Process
import com.rocketgod.mayhem.core.platform.Threads

/** The thread priorities the shared core's DSP threads ask for. */
class AndroidThreads : Threads {
    /** The radio worker: as high as the platform lets an ordinary app thread go. */
    override fun audioThread() { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } }

    /** For the threads that must not miss a buffer (the network radio's). */
    override fun urgentAudioThread() { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } }

    /**
     * The highest the platform gives an app thread. Java's Thread.MAX_PRIORITY is the VM's own scale, not the
     * platform's, so the urgent audio priority is the closest match.
     */
    override fun nice(n: Int) {
        runCatching { Process.setThreadPriority(n) }
    }

    override fun maxPriorityThread() { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } }
}
