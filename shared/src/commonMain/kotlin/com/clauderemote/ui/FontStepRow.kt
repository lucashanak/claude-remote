package com.clauderemote.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

internal val TERMINAL_FONT_RANGE = 8..32
internal val CHAT_FONT_RANGE = 0.7f..1.6f

/** "A- 14 A+" of the terminal's menu, for the view on the screen: the chat's scale or the terminal's size. */
@Composable
internal fun FontStepRow(
    chat: Boolean,
    chatScale: Float,
    terminalSize: Int,
    onChatScale: (Float) -> Unit,
    onTerminalSize: (Int) -> Unit,
) {
    val c = CRTheme.colors
    @Composable
    fun Step(label: String, by: Int) {
        val chatNext = (chatScale + by * 0.1f).coerceIn(CHAT_FONT_RANGE)
        val terminalNext = (terminalSize + by).coerceIn(TERMINAL_FONT_RANGE)
        FilledTonalButton(
            onClick = { if (chat) onChatScale(chatNext) else onTerminalSize(terminalNext) },
            // 0.7f reached by steps of 0.1f is not exactly 0.7f
            enabled = if (chat) kotlin.math.abs(chatNext - chatScale) > 0.005f else terminalNext != terminalSize,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = c.surface2, contentColor = c.text,
                disabledContainerColor = c.surface2, disabledContentColor = c.textDim,
            ),
            modifier = Modifier.size(32.dp), contentPadding = PaddingValues(0.dp),
        ) { Text(label) }
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(if (chat) "Font (chat): " else "Font (terminal): ", style = CRType.bodyDim, color = c.textDim)
        Step("A-", -1)
        Spacer(Modifier.width(12.dp))
        Text(
            if (chat) "${kotlin.math.round(chatScale * 100.0).toInt()}%" else "$terminalSize",
            style = CRType.cardTitle,
            color = c.text,
        )
        Spacer(Modifier.width(12.dp))
        Step("A+", +1)
    }
}
