package com.rocketgod.mayhem.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.desktop.platform.DesktopPlatform
import com.rocketgod.mayhem.desktop.usb.DesktopHackRf
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicReference

fun main() {
    // Installed once, like MainActivity does: the engine reads these services from its own threads, and a second
    // install would swap them under a running receiver.
    if (CorePlatform.installed == null) CorePlatform.install(DesktopPlatform())
    application {
        Window(
            onCloseRequest = {
                DesktopHackRf.abort()
                exitApplication()
            },
            title = "Mayhem Desktop",
        ) {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) { ReceiverPanel() }
            }
        }
    }
}

/** Minimum useful desktop surface for MD-007: connect, see the transport status, stop. */
@Composable
private fun ReceiverPanel() {
    val status = remember { MutableStateFlow("No HackRF session. Attach a HackRF One (WinUSB) and connect.") }
    val rx = remember { AtomicReference<Thread?>(null) }
    val busy = remember { mutableStateOf(false) }
    val text by status.collectAsState()

    fun connect() {
        if (busy.value) return
        busy.value = true
        status.value = "HackRF: opening…"
        // A plain receiver on the demo station, the same defaults the Android build opens with.
        SdrEngine.configure(
            SdrEngine.Mode.NFM,
            DesktopHackRf.targetFreqHz,
            DesktopHackRf.targetRateHz,
            DesktopHackRf.ovrLnaDb,
            DesktopHackRf.ovrVgaDb,
            DesktopHackRf.ovrAmp != 0,
            null,
        )
        val t = Thread({
            runCatching { DesktopHackRf.start { s -> status.value = s } }
                .onFailure { status.value = "HackRF: ${it.message ?: it.javaClass.simpleName}" }
            if (!DesktopHackRf.running) Radio.attached(Radio.Kind.NONE)
            busy.value = false
            rx.set(null)
        }, "desktop-hackrf")
        t.isDaemon = true
        rx.set(t)
        t.start()
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Mayhem Desktop", style = MaterialTheme.typography.headlineMedium)
        Text(text)
        Button(
            enabled = !busy.value || rx.get() != null,
            onClick = {
                if (rx.get() != null) {
                    DesktopHackRf.abort()
                    status.value = "HackRF: stopping…"
                } else connect()
            },
        ) { Text(if (rx.get() != null) "STOP" else "CONNECT HACKRF") }
    }
}
