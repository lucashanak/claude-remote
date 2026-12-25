package com.clauderemote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** One choice of a few. Options that do not fit beside each other go on a next line; a label is never broken. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> Segmented(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: (T) -> String = { it.toString() },
    /** False = shown dimmed and not to be changed. */
    enabled: Boolean = true,
) {
    val outer = RoundedCornerShape(10.dp)
    FlowRow(
        modifier
            .selectableGroup()
            .alpha(if (enabled) 1f else 0.45f)
            .background(CRTheme.colors.surface2, outer)
            .border(1.dp, CRTheme.colors.border, outer)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { opt ->
            val active = opt == selected
            val inner = RoundedCornerShape(8.dp)
            Text(
                label(opt),
                style = CRType.pill,
                color = if (active) CRTheme.colors.accentInk else CRTheme.colors.textDim,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .selectable(selected = active, enabled = enabled, role = Role.RadioButton) { onSelect(opt) }
                    .background(if (active) CRTheme.colors.accent else androidx.compose.ui.graphics.Color.Transparent, inner)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}
