package com.clauderemote.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.isMobile
import com.clauderemote.ui.theme.CRTheme

/** The smallest height and width of something a finger has to hit. */
internal val TOUCH_TARGET = 44.dp

/**
 * A [Pill] that is picked: it looks the same, but on a phone ([touch]) the area that takes the tap is as big as a finger.
 * [multi] = any number of them may be on (a checkbox), else one of the row (a radio button).
 */
@Composable
fun ChoicePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    background: Color = if (selected) CRTheme.colors.tintAccent else CRTheme.colors.surface2,
    foreground: Color = if (selected) CRTheme.colors.accent else CRTheme.colors.textDim,
    borderColor: Color? = null,
    multi: Boolean = false,
    touch: Boolean = isMobile,
) {
    val size = if (touch) Modifier.defaultMinSize(minWidth = TOUCH_TARGET, minHeight = TOUCH_TARGET) else Modifier
    val pick = if (multi) Modifier.toggleable(selected, role = Role.Checkbox) { onClick() }
    else Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick)
    Box(Modifier.clip(RoundedCornerShape(999.dp)).then(pick).then(size), contentAlignment = Alignment.Center) {
        Pill(text = text, background = background, foreground = foreground, borderColor = borderColor)
    }
}
