package com.secretarrow.flap.core.designsystem

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

private val White = Color(0xFFFFFFFF)

private val DarkScheme =
    darkColorScheme(
        primary = FlPrimary,
        onPrimary = FlOnPrimary,
        primaryContainer = FlPrimaryContainer,
        onPrimaryContainer = FlOnPrimaryContainer,
        secondary = FlSecondary,
        onSecondary = White,
        secondaryContainer = FlSecondaryContainer,
        onSecondaryContainer = FlOnSecondaryContainer,
        tertiary = FlTertiary,
        onTertiary = FlOnTertiary,
        error = FlError,
        onError = White,
        errorContainer = FlErrorContainer,
        onErrorContainer = FlOnErrorContainer,
        background = FlBackground,
        onBackground = FlOnBackground,
        surface = FlSurface,
        onSurface = FlOnSurface,
        surfaceVariant = FlSurfaceVariant,
        onSurfaceVariant = FlOnSurfaceVariant,
        outline = FlOutline,
        outlineVariant = FlOutlineVariant,
        scrim = FlScrim,
    )

private val LightScheme =
    lightColorScheme(
        primary = Color(0xFF0891B2),
        onPrimary = White,
        primaryContainer = Color(0xFFCFF8FE),
        onPrimaryContainer = Color(0xFF00363F),
        secondary = Color(0xFF6D28D9),
        onSecondary = White,
        tertiary = Color(0xFF059669),
        background = Color(0xFFF6F8FC),
        onBackground = Color(0xFF171C26),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF171C26),
        surfaceVariant = Color(0xFFE9EEF6),
        onSurfaceVariant = Color(0xFF445066),
        outline = Color(0xFFA9B4C6),
        outlineVariant = Color(0xFFDCE3ED),
    )

/** Extra semantic colors not covered by the M3 scheme. */
data class FlExtraColors(
    val warning: Color = FlWarning,
    val warningContainer: Color = FlWarningContainer,
    val onWarningContainer: Color = FlOnWarningContainer,
    val success: Color = FlSuccessGreen,
    val gradientStart: Color = FlGradientStart,
    val gradientEnd: Color = FlGradientEnd,
    val surfaceElevated: Color = FlSurfaceElevated,
)

val LocalFlExtraColors = staticCompositionLocalOf { FlExtraColors() }

/** Dark-mode extra colors: the bright FL identity palette (unchanged). */
private val DarkFlExtraColors = FlExtraColors()

/**
 * Light-mode extra colors: the CTA gradient deepens to cyan-600/violet-700 so
 * the white onPrimary label of [FlButton] stays readable, and the warning
 * container pair turns light-amber so Warning banners match the light scheme's
 * other containers instead of rendering as inverted dark blocks.
 */
private val LightFlExtraColors =
    FlExtraColors(
        warningContainer = FlWarningContainerLight,
        onWarningContainer = FlOnWarningContainerLight,
        gradientStart = FlGradientStartLight,
        gradientEnd = FlGradientEndLight,
    )

/** FL brand theme. Dark is the primary identity; light follows the system setting. */
@Composable
fun FlTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val scheme = if (darkTheme) DarkScheme else LightScheme
    val extraColors = if (darkTheme) DarkFlExtraColors else LightFlExtraColors
    CompositionLocalProvider(LocalFlExtraColors provides extraColors) {
        MaterialTheme(
            colorScheme = scheme,
            typography = FlTypography,
            content = content,
        )
    }
}
