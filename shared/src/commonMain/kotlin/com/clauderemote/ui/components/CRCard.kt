package com.clauderemote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRVariant

/** Top and bottom of a Glass card. A tint is laid over an opaque surface first: raising its alpha would turn it into the plain accent. */
internal fun glassCardColors(background: Color, surface: Color): Pair<Color, Color> {
    val base = if (background != surface && background.alpha < 1f) background.compositeOver(surface.copy(alpha = 1f)) else background
    return base.copy(alpha = 0.85f) to base.copy(alpha = 0.45f)
}

/** A card; its children stand under each other. */
@Composable
fun CRCard(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(CRTheme.metrics.cardPad),
    background: Color = CRTheme.colors.surface,
    borderColor: Color = CRTheme.colors.border,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(CRTheme.metrics.cardRadius)
    val isGlass = CRTheme.variant == CRVariant.Glass
    val effectiveBorder = if (isGlass) CRTheme.colors.accent.copy(alpha = 0.18f) else borderColor

    val bgModifier = if (isGlass) {
        val (surf, surfBottom) = glassCardColors(background, CRTheme.colors.surface)
        Modifier.background(
            Brush.verticalGradient(listOf(surf, surfBottom)),
            shape,
        )
    } else {
        Modifier.background(background, shape)
    }

    Column(
        modifier
            .then(bgModifier)
            .border(if (isGlass) 1.5.dp else 1.dp, effectiveBorder, shape)
            .padding(padding)
    ) { content() }
}
