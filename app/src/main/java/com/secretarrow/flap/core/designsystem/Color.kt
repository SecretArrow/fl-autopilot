package com.secretarrow.flap.core.designsystem

import androidx.compose.ui.graphics.Color

// Dark-first palette: deep-space navy with electric cyan and violet accents.
val FlBackground = Color(0xFF0B0F1A)
val FlSurface = Color(0xFF111827)
val FlSurfaceVariant = Color(0xFF1B2334)
val FlSurfaceElevated = Color(0xFF1E293B)
val FlPrimary = Color(0xFF22D3EE)
val FlOnPrimary = Color(0xFF06222B)
val FlPrimaryContainer = Color(0xFF0E3A47)
val FlOnPrimaryContainer = Color(0xFF7EE3F4)
val FlSecondary = Color(0xFF8B5CF6)
val FlSecondaryContainer = Color(0xFF2E2260)
val FlOnSecondaryContainer = Color(0xFFC4B5FD)
val FlTertiary = Color(0xFF34D399)
val FlOnTertiary = Color(0xFF05301F)
val FlError = Color(0xFFF87171)
val FlErrorContainer = Color(0xFF4C1D1D)
val FlOnErrorContainer = Color(0xFFFCA5A5)
val FlWarning = Color(0xFFFBBF24)
val FlWarningContainer = Color(0xFF4A3A0B)
val FlOnWarningContainer = Color(0xFFFDE68A)
val FlOnBackground = Color(0xFFE5E9F2)
val FlOnSurface = Color(0xFFE5E9F2)
val FlOnSurfaceVariant = Color(0xFF9AA6BD)
val FlOutline = Color(0xFF2C3850)
val FlOutlineVariant = Color(0xFF223048)
val FlScrim = Color(0xB3000000)
val FlSuccessGreen = Color(0xFF34D399)
val FlGradientStart = FlPrimary
val FlGradientEnd = FlSecondary

// Light-mode equivalents for the THEME-DEPENDENT extra colors (FlTheme picks the
// set per scheme): the bright dark-mode gradient + white label fails contrast on
// the light scheme, so the CTA gradient deepens to cyan-600/violet-700, and the
// near-black warning container pair becomes a light-amber pair so Warning
// banners never render as inverted dark blocks in light mode.
val FlGradientStartLight = Color(0xFF0891B2)
val FlGradientEndLight = Color(0xFF6D28D9)
val FlWarningContainerLight = Color(0xFFFEF3C7)
val FlOnWarningContainerLight = Color(0xFF713F12)
