package com.clauderemote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.isMobile
import com.clauderemote.ui.theme.CRAccent
import com.clauderemote.ui.theme.CRTheme

/** An account's colors to pick from: small dots, on a phone ([touch]) each in an area as big as a finger. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColorDots(
    selected: CRAccent?,
    onPick: (CRAccent) -> Unit,
    modifier: Modifier = Modifier,
    touch: Boolean = isMobile,
) {
    val area = if (touch) TOUCH_TARGET else 20.dp
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(if (touch) 0.dp else 4.dp)) {
        CRAccent.entries.forEach { accent ->
            val picked = accent == selected
            Box(
                Modifier.size(area).clip(CircleShape)
                    .selectable(picked, role = Role.RadioButton) { onPick(accent) }
                    .semantics { contentDescription = accent.label },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(if (picked) 20.dp else 16.dp)
                        .background(accent.color, CircleShape)
                        .then(if (picked) Modifier.border(2.dp, CRTheme.colors.text, CircleShape) else Modifier),
                )
            }
        }
    }
}
