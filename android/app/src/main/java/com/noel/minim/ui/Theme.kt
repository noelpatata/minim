package com.noel.minim.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** The PC version's palette (app.slint Theme). */
object C {
    val bg = Color(0xFF0F0F12)
    val side = Color(0xFF0B0B0E)
    val surface = Color(0xFF18181D)
    val raised = Color(0xFF222229)
    val field = Color(0xFF1B1B21)
    val line = Color(0x10FFFFFF)
    val text = Color(0xFFF2F2F4)
    val dim = Color(0xFF9D9DAA)
    val faint = Color(0xFF64646F)
    val accent = Color(0xFFE8584F)
    val pill = Color(0xFFE9E9EE)
}

@Composable
fun MinimTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = C.accent,
            onPrimary = Color.White,
            background = C.bg,
            surface = C.surface,
            surfaceContainer = C.surface,
            surfaceContainerLow = C.surface,
            surfaceContainerHigh = C.raised,
            onSurface = C.text,
            onSurfaceVariant = C.dim,
            outline = C.faint,
        ),
        content = content,
    )
}
