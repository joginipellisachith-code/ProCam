package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val OptixDarkColorScheme = darkColorScheme(
    primary = PrecisionAmber,
    onPrimary = VoidBlack,
    primaryContainer = PrecisionAmberContainer,
    onPrimaryContainer = PrecisionAmber,
    secondary = OpticalMint,
    onSecondary = VoidBlack,
    secondaryContainer = OpticalMintContainer,
    onSecondaryContainer = OpticalMint,
    tertiary = CinemaCrimson,
    onTertiary = ChalkWhite,
    tertiaryContainer = CinemaCrimsonContainer,
    onTertiaryContainer = CinemaCrimson,
    background = VoidBlack,
    onBackground = ChalkWhite,
    surface = ObsidianSurface,
    onSurface = ChalkWhite,
    surfaceVariant = GunmetalDeck,
    onSurfaceVariant = TitaniumMuted,
    surfaceContainerHigh = SlateElevated,
    outline = HairlineBorder,
    outlineVariant = GunmetalDeck,
    error = CinemaCrimson,
    onError = ChalkWhite
)

@Composable
fun OptixRawTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = OptixDarkColorScheme,
        typography = OptixTypography,
        content = content
    )
}
