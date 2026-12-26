package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.session.service.OutgoingMessage
import com.clauderemote.ui.theme.*

/** What [OutgoingStrip] says about one message (batch B6, R10). */
internal fun outgoingLine(m: OutgoingMessage): String {
    val what = m.key.takeIf { m.text == null && it.isNotEmpty() }
    val line = when (m.state) {
        OutgoingMessage.State.SENDING -> "Odesílá se"
        OutgoingMessage.State.NOT_SENT -> "Nedošlo: ${m.reason}"
        OutgoingMessage.State.MAYBE -> "Možná došlo, zkontroluj v přepisu"
    }
    return if (what == null) line else "$what: $line"
}

/** What the strip has room for: every "Možná došlo" (it holds back the next messages until the user settles it), then the newest others. */
internal fun stripMessages(messages: List<OutgoingMessage>): List<OutgoingMessage> {
    val (maybe, others) = messages.partition { it.state == OutgoingMessage.State.MAYBE }
    val shown = maybe + others.takeLast((3 - maybe.size).coerceAtLeast(1))
    return messages.filter { it in shown }
}

/**
 * The chat's messages that are still on their way or did not certainly arrive, above the input field. Nothing here sends
 * anything again: "Vrátit do pole" gives the text back to the user, "Zahodit" forgets it.
 */
@Composable
internal fun OutgoingStrip(messages: List<OutgoingMessage>, onRestore: (OutgoingMessage) -> Unit, onDrop: (OutgoingMessage) -> Unit) {
    if (messages.isEmpty()) return
    val c = CRTheme.colors
    BoxWithConstraints(Modifier.fillMaxWidth().background(c.surface2).padding(horizontal = 12.dp, vertical = 4.dp)) {
        // Beside the buttons the reason would wrap inside its words once the text is this large for the width.
        val buttonsBelow = maxWidth / LocalDensity.current.fontScale < 300.dp
        Column {
            for (m in stripMessages(messages)) {
                val open = m.state == OutgoingMessage.State.SENDING
                val text = @Composable { modifier: Modifier ->
                    Column(modifier.padding(vertical = 2.dp)) {
                        Text(outgoingLine(m), style = CRType.pill, color = if (open) c.textDim else c.text)
                        m.text?.let { Text(it.trim(), style = CRType.monoTiny, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
                val buttons = @Composable {
                    if (!open) {
                        if (m.text != null) StripAction("Vrátit do pole", c.accent) { onRestore(m) }
                        StripAction("Zahodit", c.textDim) { onDrop(m) }
                    }
                }
                if (buttonsBelow) {
                    text(Modifier.fillMaxWidth())
                    Row(Modifier.align(Alignment.End)) { buttons() }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) { text(Modifier.weight(1f)); buttons() }
                }
            }
        }
    }
}

@Composable
private fun StripAction(label: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick).heightIn(min = 40.dp).padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = CRType.pill, color = color) }
}
