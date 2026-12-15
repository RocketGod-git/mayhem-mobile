package com.rocketgod.mayhem.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight

@Composable
fun LocationOffDialog(onSettings: () -> Unit, onDismiss: () -> Unit) {
    val accent = Palette.accent
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.surface,
        titleContentColor = accent,
        textContentColor = Palette.ink,
        title = { Text("Location is not allowed", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = { Text("Android will not ask again. Allow location for Mayhem in its app settings.", fontFamily = Mono) },
        confirmButton = { TextButton(onClick = onSettings) { Text("APP SETTINGS", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("CLOSE", color = Palette.muted, fontFamily = Mono) } },
    )
}
