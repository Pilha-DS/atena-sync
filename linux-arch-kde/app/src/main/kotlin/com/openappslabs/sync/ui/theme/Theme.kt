/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

@Immutable
data class KdeColors(
    val isDark: Boolean,
    val accent: Color,
    val background: Color,
    val sidebar: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val foreground: Color,
    val muted: Color,
    val outline: Color,
    val negative: Color,
    val selectionSoft: Color
)

val LocalKdeColors = staticCompositionLocalOf { fallback(true) }

fun readKdeColors(file: Path, darkFallback: Boolean = true): KdeColors {
    val values = runCatching {
        if (!Files.exists(file)) return@runCatching null
        parseKdeGlobals(Files.readAllLines(file))
    }.getOrNull() ?: return fallback(darkFallback)

    fun color(section: String, key: String): Color? =
        values["$section/$key"]?.let(::parseKdeColor)

    val background = color("Colors:Window", "BackgroundNormal")
        ?: color("Colors:View", "BackgroundNormal")
        ?: return fallback(darkFallback)
    val foreground = color("Colors:Window", "ForegroundNormal")
        ?: color("Colors:View", "ForegroundNormal")
        ?: return fallback(darkFallback)
    val viewBg = color("Colors:View", "BackgroundNormal") ?: background
    val buttonBg = color("Colors:Button", "BackgroundNormal") ?: viewBg
    val accent = color("General", "AccentColor")
        ?: color("Colors:Selection", "BackgroundNormal")
        ?: fallback(background.luminance() < 0.5f).accent
    val negative = color("Colors:View", "ForegroundNegative")
        ?: color("Colors:Window", "ForegroundNegative")
        ?: fallback(background.luminance() < 0.5f).negative
    val inactive = color("Colors:Window", "ForegroundInactive")
        ?: color("Colors:View", "ForegroundInactive")
    val isDark = background.luminance() < 0.5f
    // Prefer a readable muted tone: never darker than ~60% of the fg luminance.
    val muted = inactive?.takeIf { it.luminance() > 0.35f || !isDark }
        ?: foreground.copy(alpha = if (isDark) 0.78f else 0.68f)

    return KdeColors(
        isDark = isDark,
        accent = accent,
        background = background,
        sidebar = if (isDark) lerp(background, Color.Black, 0.18f) else lerp(background, Color.White, 0.35f),
        surface = viewBg,
        surfaceVariant = buttonBg,
        foreground = foreground,
        muted = muted,
        outline = foreground.copy(alpha = if (isDark) 0.18f else 0.14f),
        negative = negative,
        selectionSoft = accent.copy(alpha = if (isDark) 0.22f else 0.16f)
    )
}

private fun lerp(a: Color, b: Color, t: Float): Color {
    val x = t.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * x,
        green = a.green + (b.green - a.green) * x,
        blue = a.blue + (b.blue - a.blue) * x,
        alpha = a.alpha + (b.alpha - a.alpha) * x
    )
}

private fun fallback(isDark: Boolean): KdeColors = if (isDark) {
    KdeColors(
        isDark = true,
        accent = Color(0xFFF0B429),
        background = Color(0xFF1E2124),
        sidebar = Color(0xFF171A1C),
        surface = Color(0xFF232629),
        surfaceVariant = Color(0xFF2C3034),
        foreground = Color(0xFFEFF0F1),
        muted = Color(0xFFB0B3B8),
        outline = Color(0x33FFFFFF),
        negative = Color(0xFFE35656),
        selectionSoft = Color(0x38F0B429)
    )
} else {
    KdeColors(
        isDark = false,
        accent = Color(0xFF8A5A00),
        background = Color(0xFFF7F7F8),
        sidebar = Color(0xFFEEEEF0),
        surface = Color(0xFFFFFFFF),
        surfaceVariant = Color(0xFFE8E8EA),
        foreground = Color(0xFF232629),
        muted = Color(0xFF5A5E63),
        outline = Color(0x24000000),
        negative = Color(0xFFB3261E),
        selectionSoft = Color(0x298A5A00)
    )
}

internal fun parseKdeGlobals(lines: List<String>): Map<String, String> {
    val values = mutableMapOf<String, String>()
    var section = ""
    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        if (line.startsWith("[") && line.endsWith("]")) {
            section = line.substring(1, line.length - 1)
            continue
        }
        val separator = line.indexOf('=')
        if (separator <= 0) continue
        values["$section/${line.substring(0, separator).trim()}"] = line.substring(separator + 1).trim()
    }
    return values
}

internal fun parseKdeColor(value: String): Color? {
    val parts = value.split(',').map { it.trim().toIntOrNull() }
    if (parts.size < 3) return null
    val red = parts[0] ?: return null
    val green = parts[1] ?: return null
    val blue = parts[2] ?: return null
    return Color(red.coerceIn(0, 255), green.coerceIn(0, 255), blue.coerceIn(0, 255))
}

@Composable
fun rememberKdeColors(file: Path, pollMs: Long = KDE_POLL_MS): KdeColors {
    val systemDark = isSystemInDarkTheme()
    var colors by remember(file) { mutableStateOf(readKdeColors(file, darkFallback = systemDark)) }

    LaunchedEffect(file, systemDark) {
        var stamp = fileStamp(file)
        while (true) {
            delay(pollMs)
            val current = fileStamp(file)
            if (current != stamp) {
                stamp = current
                colors = readKdeColors(file, darkFallback = systemDark)
            }
        }
    }

    return colors
}

private fun fileStamp(file: Path): Long? = runCatching {
    val attributes = Files.readAttributes(file, BasicFileAttributes::class.java)
    attributes.lastModifiedTime().toMillis() * 31 + attributes.size()
}.getOrNull()

private const val KDE_POLL_MS = 1_000L

private val SyncTypography = Typography(
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 16.sp)
)

@Composable
fun SyncUiTheme(file: Path, content: @Composable () -> Unit) {
    val colors = rememberKdeColors(file)
    val onAccent = if (colors.accent.luminance() > 0.45f) Color(0xFF101314) else Color.White

    val scheme = if (colors.isDark) {
        darkColorScheme(
            primary = colors.accent,
            onPrimary = onAccent,
            secondary = colors.accent,
            onSecondary = onAccent,
            background = colors.background,
            onBackground = colors.foreground,
            surface = colors.surface,
            onSurface = colors.foreground,
            surfaceVariant = colors.surfaceVariant,
            onSurfaceVariant = colors.muted,
            outline = colors.outline,
            outlineVariant = colors.outline,
            error = colors.negative,
            onError = Color.White
        )
    } else {
        lightColorScheme(
            primary = colors.accent,
            onPrimary = onAccent,
            secondary = colors.accent,
            onSecondary = onAccent,
            background = colors.background,
            onBackground = colors.foreground,
            surface = colors.surface,
            onSurface = colors.foreground,
            surfaceVariant = colors.surfaceVariant,
            onSurfaceVariant = colors.muted,
            outline = colors.outline,
            outlineVariant = colors.outline,
            error = colors.negative,
            onError = Color.White
        )
    }

    CompositionLocalProvider(LocalKdeColors provides colors) {
        MaterialTheme(colorScheme = scheme, typography = SyncTypography, content = content)
    }
}
