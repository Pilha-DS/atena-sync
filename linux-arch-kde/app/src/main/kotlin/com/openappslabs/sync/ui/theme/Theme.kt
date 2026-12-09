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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Single source of truth for the Atena Sync identity. Every screen reads these
 * tokens instead of hardcoding colors, radii or spacing.
 */
@Immutable
data class AtenaColors(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val primary: Color,
    val onPrimary: Color,
    /** Accent tone that stays readable when used as text/icon on [background]. */
    val accentText: Color,
    val text: Color,
    val textMuted: Color,
    val border: Color,
    val success: Color,
    val error: Color,
    val warning: Color,
    val primaryContainer: Color,
    val successContainer: Color,
    val errorContainer: Color
)

val AtenaDarkColors = AtenaColors(
    isDark = true,
    background = Color(0xFF181A1F),
    surface = Color(0xFF22252B),
    surfaceAlt = Color(0xFF292C33),
    primary = Color(0xFFF4C44E),
    onPrimary = Color(0xFF201A0B),
    accentText = Color(0xFFF4C44E),
    text = Color(0xFFF1F2F4),
    textMuted = Color(0xFF999FAE),
    border = Color(0xFF343740),
    success = Color(0xFF80DBAD),
    error = Color(0xFFFF9393),
    warning = Color(0xFFF4C44E),
    primaryContainer = Color(0xFF3C3729),
    successContainer = Color(0xFF243C32),
    errorContainer = Color(0xFF3A2729)
)

val AtenaLightColors = AtenaColors(
    isDark = false,
    background = Color(0xFFF4F5F7),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFECEEF1),
    primary = Color(0xFFF4C44E),
    onPrimary = Color(0xFF201A0B),
    accentText = Color(0xFF8A6000),
    text = Color(0xFF1A1C20),
    textMuted = Color(0xFF5E6470),
    border = Color(0xFFE0E3E8),
    success = Color(0xFF1F7A4E),
    error = Color(0xFFB3261E),
    warning = Color(0xFF8A6000),
    primaryContainer = Color(0xFFFBF1D6),
    successContainer = Color(0xFFE3F5EC),
    errorContainer = Color(0xFFFBE5E3)
)

object Spacing {
    val xxs: Dp = 2.dp
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val xl: Dp = 24.dp
    val xxl: Dp = 32.dp
}

object Radius {
    val card: Dp = 14.dp
    val button: Dp = 11.dp
    val field: Dp = 10.dp
    val icon: Dp = 12.dp
}

val CardShape = RoundedCornerShape(Radius.card)
val ButtonShape = RoundedCornerShape(Radius.button)
val FieldShape = RoundedCornerShape(Radius.field)
val IconShape = RoundedCornerShape(Radius.icon)
val PillShape = RoundedCornerShape(percent = 50)

/** 150–250 ms per the interface guide; Motion uses these instead of ad-hoc values. */
object Motion {
    const val fast = 150
    const val normal = 200
}

enum class ThemeMode { System, Dark, Light }

val LocalAtenaColors = staticCompositionLocalOf { AtenaDarkColors }

/** Short accessor: `Atena.colors.primary`. */
object Atena {
    val colors: AtenaColors
        @Composable get() = LocalAtenaColors.current
}

private val AtenaTypography = Typography(
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 19.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 16.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp)
)

@Composable
fun AtenaTheme(mode: ThemeMode = ThemeMode.System, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
    }
    val colors = if (dark) AtenaDarkColors else AtenaLightColors
    val scheme = if (dark) {
        darkColorScheme(
            primary = colors.primary,
            onPrimary = colors.onPrimary,
            secondary = colors.primary,
            onSecondary = colors.onPrimary,
            background = colors.background,
            onBackground = colors.text,
            surface = colors.surface,
            onSurface = colors.text,
            surfaceVariant = colors.surfaceAlt,
            onSurfaceVariant = colors.textMuted,
            outline = colors.border,
            outlineVariant = colors.border,
            error = colors.error,
            onError = Color.White
        )
    } else {
        lightColorScheme(
            primary = colors.primary,
            onPrimary = colors.onPrimary,
            secondary = colors.primary,
            onSecondary = colors.onPrimary,
            background = colors.background,
            onBackground = colors.text,
            surface = colors.surface,
            onSurface = colors.text,
            surfaceVariant = colors.surfaceAlt,
            onSurfaceVariant = colors.textMuted,
            outline = colors.border,
            outlineVariant = colors.border,
            error = colors.error,
            onError = Color.White
        )
    }
    CompositionLocalProvider(LocalAtenaColors provides colors) {
        MaterialTheme(colorScheme = scheme, typography = AtenaTypography, content = content)
    }
}
