package com.clauderemote.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.compositeOver

val LocalCRVariant = compositionLocalOf { CRVariant.Classic }
val LocalCRDensity = compositionLocalOf { CRDensity.Regular }
val LocalCRAccent = compositionLocalOf { CRAccent.Sky }
val LocalCRColors = compositionLocalOf<CRColorScheme> { error("No CRColors provided") }
val LocalCRMetrics = compositionLocalOf<CRMetrics> { error("No CRMetrics provided") }
val LocalCRStatusViz = compositionLocalOf { CRStatusViz.Pill }
val LocalCRTerminalView = compositionLocalOf { CRTerminalView.Raw }
val LocalCRTerminalScheme = compositionLocalOf { CRTerminalScheme.Default }

object CRTheme {
    val colors: CRColorScheme @Composable @ReadOnlyComposable get() = LocalCRColors.current
    val metrics: CRMetrics @Composable @ReadOnlyComposable get() = LocalCRMetrics.current
    val variant: CRVariant @Composable @ReadOnlyComposable get() = LocalCRVariant.current
    val density: CRDensity @Composable @ReadOnlyComposable get() = LocalCRDensity.current
    val accent: CRAccent @Composable @ReadOnlyComposable get() = LocalCRAccent.current
    val statusViz: CRStatusViz @Composable @ReadOnlyComposable get() = LocalCRStatusViz.current
    val terminalView: CRTerminalView @Composable @ReadOnlyComposable get() = LocalCRTerminalView.current
    val terminalScheme: CRTerminalScheme @Composable @ReadOnlyComposable get() = LocalCRTerminalScheme.current
}

/**
 * [colors] for Material's own components (dialogs, menus, buttons, text fields). Complete, so that nothing falls back
 * to Material's baseline violet, and opaque, so that a dialog in Glass is not see-through.
 */
internal fun crMaterialScheme(colors: CRColorScheme): ColorScheme {
    val surface = colors.surface.compositeOver(colors.bg)
    val surface2 = colors.surface2.compositeOver(colors.bg)
    val accentBox = colors.tintAccent.compositeOver(surface)
    return darkColorScheme(
        primary = colors.accent,
        onPrimary = colors.accentInk,
        primaryContainer = accentBox,
        onPrimaryContainer = colors.text,
        secondary = colors.accent,
        onSecondary = colors.accentInk,
        secondaryContainer = accentBox,
        onSecondaryContainer = colors.text,
        tertiary = colors.accent,
        onTertiary = colors.accentInk,
        tertiaryContainer = accentBox,
        onTertiaryContainer = colors.text,
        background = colors.bg,
        onBackground = colors.text,
        surface = surface,
        onSurface = colors.text,
        surfaceVariant = surface2,
        onSurfaceVariant = colors.textDim,
        surfaceContainerLowest = colors.bg,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surface,
        surfaceContainerHighest = surface2,
        error = colors.disconnected,
        onError = colors.accentInk,
        errorContainer = colors.tintRed.compositeOver(surface),
        onErrorContainer = colors.text,
        outline = colors.border,
        outlineVariant = colors.border,
    )
}

@Composable
fun CRTheme(
    appearance: AppearanceState,
    content: @Composable () -> Unit,
) {
    val colors = remember(appearance.variant, appearance.accent) {
        CRColorTokens.forVariant(appearance.variant, appearance.accent)
    }
    val metrics = remember(appearance.density) {
        CRMetrics.forDensity(appearance.density)
    }
    CompositionLocalProvider(
        LocalCRVariant provides appearance.variant,
        LocalCRDensity provides appearance.density,
        LocalCRAccent provides appearance.accent,
        LocalCRColors provides colors,
        LocalCRMetrics provides metrics,
        LocalCRStatusViz provides appearance.statusViz,
        LocalCRTerminalView provides appearance.terminalView,
        LocalCRTerminalScheme provides appearance.terminalScheme,
    ) {
        MaterialTheme(
            colorScheme = crMaterialScheme(colors),
            // Bundled default font (desktop) so no Material text resolves the
            // system SansSerif family → no "Array is empty" font crash on launch.
            typography = crTypography(),
        ) {
            content()
        }
    }
}
