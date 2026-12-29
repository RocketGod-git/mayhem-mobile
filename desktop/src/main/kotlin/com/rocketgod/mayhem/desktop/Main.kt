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

fun main() {
    // Installed once, like MainActivity does: the engine reads these services from its own threads, and a second
    // install would swap them under a running receiver.
    if (CorePlatform.installed == null) {
        CorePlatform.install(DesktopPlatform())
        // Same order as MainActivity: units, then gains, so the saved dial, gains and output watch are restored.
        Units.load()
        SdrEngine.loadGains()
    }
    application {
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
}

/** Nine tenths of the screen, in dp: the window opens beside the phone's proportions, not off the edge. */
private fun initialWindowDp(): DpSize {
    val config = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    val scale = config.defaultTransform.scaleX.toFloat().coerceAtLeast(1f)
    val w = config.bounds.width / scale
    val h = config.bounds.height / scale
    return DpSize((w * 0.94f).dp, (h * 0.92f).dp)
}

