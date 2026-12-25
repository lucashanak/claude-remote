package com.clauderemote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRFontSans
import com.clauderemote.ui.theme.CRTheme
import kotlin.math.abs

@Composable
fun ServerGlyph(
    name: String,
    modifier: Modifier = Modifier.size(36.dp),
) {
    val palette = listOf(
        CRTheme.colors.accent,
        CRTheme.colors.ready,
        CRTheme.colors.working,
        CRTheme.colors.approval,
        CRTheme.colors.modePlan,
    )
    val seed = abs(name.hashCode())
    val bg: Color = palette[seed % palette.size].copy(alpha = 0.25f)
    val fg: Color = palette[seed % palette.size]
    val measurer = rememberTextMeasurer()
    // Drawn, not laid out: the letters follow the mark's own size and never the system font size, and a parent may
    // still ask for intrinsic sizes (BoxWithConstraints could not answer; the side panel's rows do ask).
    Box(
        modifier
            .background(bg, RoundedCornerShape(10.dp))
            .drawBehind {
                val side = size.minDimension
                val (letters, share) = glyphLetters(side.toDp().value)
                val text = measurer.measure(
                    name.take(letters).uppercase(),
                    TextStyle(color = fg, fontFamily = CRFontSans, fontWeight = FontWeight.W700, fontSize = (side * share).toSp()),
                    softWrap = false,
                    maxLines = 1,
                )
                drawText(text, topLeft = Offset((size.width - text.size.width) / 2f, (size.height - text.size.height) / 2f))
            },
    )
}

/** How many letters of the name fit a mark [sideDp] wide, and their font size as a share of it (36 dp: 13 sp, as ever). */
internal fun glyphLetters(sideDp: Float): Pair<Int, Float> = if (sideDp < 24f) 1 to 0.6f else 2 to 0.36f
