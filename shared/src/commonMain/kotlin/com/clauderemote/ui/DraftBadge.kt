package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

internal val LocalPromptDrafts = staticCompositionLocalOf { PromptDrafts.shared }

/** On the row of a session that has something written and not sent; [small] = only an icon, for a one-line row. */
@Composable
internal fun DraftBadge(sessionId: String?, modifier: Modifier = Modifier, small: Boolean = false) {
    if (sessionId !in LocalPromptDrafts.current.written) return
    val c = CRTheme.colors
    if (small) {
        Icon(Icons.Default.Edit, "Rozepsáno", tint = c.textDim, modifier = modifier.size(12.dp))
    } else {
        Text(
            "rozepsáno", style = CRType.monoTiny, color = c.textDim, maxLines = 1, softWrap = false,
            modifier = modifier.background(c.surface2, RoundedCornerShape(4.dp)).padding(horizontal = 4.dp, vertical = 1.dp),
        )
    }
}
