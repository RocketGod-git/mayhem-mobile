package com.rocketgod.mayhem

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.ref.WeakReference

// Process-scoped: a MainActivity recreated for dark mode, font scale, density or locale finds the radio thread still running.
internal object RadioConnection {
    const val NO_RADIO = "no radio, plug in a HackRF, an RTL-SDR or a PlutoSDR via USB-OTG, or connect one on your network in RADIO"
    val status = MutableStateFlow(NO_RADIO)
    val connected = MutableStateFlow(false)
    @Volatile var rxThread: Thread? = null
    @Volatile private var front: WeakReference<MainActivity>? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun attach(a: MainActivity) { front = WeakReference(a) }
    fun detach(a: MainActivity) { if (front?.get() === a) front = null }
    fun onActivity(f: (MainActivity) -> Unit) { main.post { front?.get()?.takeIf { !it.isDestroyed }?.let(f) } }
}
