package com.ht.walkie.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val CyberBg = Color(0xFF0B0F19)
val CyberSurface = Color(0xFF151C2B)
val CyberPrimary = Color(0xFF00E5FF)
val CyberAccent = Color(0xFF9D4EDD)
val CyberGreen = Color(0xFF00E676)
val CyberRed = Color(0xFFFF1744)
val CyberDim = Color(0xFF64748B)
val CyberTextPrimary = Color(0xFFF8FAFC)
val CyberTextSecondary = Color(0xFF94A3B8)

private val CyberColorScheme = darkColorScheme(
    primary = CyberPrimary,
    secondary = CyberAccent,
    background = CyberBg,
    surface = CyberSurface,
    onBackground = CyberTextPrimary,
    onSurface = CyberTextPrimary,
    onPrimary = CyberBg,
    onSecondary = CyberTextPrimary,
    error = CyberRed
)

@Composable
fun WalkieTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = CyberColorScheme,
        content = content
    )
}
