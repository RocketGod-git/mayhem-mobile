package com.rocketgod.mayhem.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.Units
import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.desktop.platform.DesktopPlatform
import com.rocketgod.mayhem.desktop.ui.MayhemColors
import com.rocketgod.mayhem.desktop.ui.Palette
import com.rocketgod.mayhem.desktop.ui.ReceiverScreen
import com.rocketgod.mayhem.desktop.usb.DesktopHackRf
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.HeadlessException
import kotlin.system.exitProcess

fun main() {
    // Installed once, like MainActivity does: the engine reads these services from its own threads, and a second
    // install would swap them under a running receiver.
    if (CorePlatform.installed == null) {
        CorePlatform.install(DesktopPlatform())
        // Same order as MainActivity: units, then gains, so the saved dial, gains and output watch are restored.
        Units.load()
        SdrEngine.loadGains()
    }
    application(exitProcessOnExit = false) {
        Window(
            onCloseRequest = {
                DesktopHackRf.abort()
                exitApplication()
            },
            title = "Mayhem Desktop",
            // A receiver wants room, but never more than the screen has: a window wider than the display is clipped.
            state = rememberWindowState(size = initialWindowDp()),
        ) {
            LaunchedEffect(Unit) { window.minimumSize = Dimension(900, 560) }
            MaterialTheme(colorScheme = MayhemColors) {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.paper) { ReceiverScreen() }
            }
        }
    }
    // exitProcessOnExit = false above: Compose's default ends the process inside exitApplication(), which can land
    // between abort() and the RX worker's finally block — leaving the radio in RX with antenna power on. The worker
    // clears DesktopHackRf.running only after mode OFF, antenna OFF, close and libusb exit, so wait for it here. Six
    // seconds also covers a wedged bring-up (its sleeps and 300 ms control transfers), which [bringUpRx] aborts.
    val deadline = System.nanoTime() + 6_000_000_000L
    while (DesktopHackRf.running && System.nanoTime() < deadline) Thread.sleep(20)
    val stillOpen = DesktopHackRf.running
    val issue = DesktopHackRf.shutdownIssue
    val msg = when {
        stillOpen -> "radio teardown did not finish within 6 s — exiting without confirmation"
        issue != null -> "window closed, $issue"
        else -> "window closed, radio worker not running"
    }
    runCatching { CorePlatform.installed?.log?.log("Desktop", msg) }
    if (stillOpen || issue != null) System.err.println("Mayhem: $msg")
    exitProcess(0)
}

/** Nine tenths of the screen, in dp: the window opens beside the phone's proportions, not off the edge. */
private fun initialWindowDp(): DpSize {
    val config = try {
        GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    } catch (e: HeadlessException) {
        null
    }
    // Measured on this 125 % display: WindowState's DpSize lays out 1:1 in user space while the content is drawn at
    // density 1.25, so the scale has to be divided out or the panes run off the right edge (the old 1444×795 window
    // fitted exactly). Headless or a display without bounds gets a fixed size instead of a zero one.
    val bounds = config?.bounds
    if (bounds == null || bounds.width <= 0 || bounds.height <= 0) return DpSize(1200.dp, 760.dp)
    val scale = config.defaultTransform.scaleX.toFloat().coerceAtLeast(1f)
    return DpSize((bounds.width / scale * 0.94f).dp, (bounds.height / scale * 0.92f).dp)
}

