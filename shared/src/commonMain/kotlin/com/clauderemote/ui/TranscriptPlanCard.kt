package com.clauderemote.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/**
 * Plan Claude submitted with ExitPlanMode, as markdown with its verdict. A
 * rejected plan also shows the tool result: it carries what the user answered.
 * Falls back to the generic row when the input holds no plan.
 */
@Composable
internal fun PlanCard(
    entry: TranscriptEntry.ToolCall,
    result: TranscriptEntry.ToolResult?,
    onFileLink: ((String) -> Unit)?,
    onVerifyPaths: (suspend (List<String>) -> Set<String>)?,
    loadImage: ServerImageLoader? = null,
    onOpenImage: OpenImagePreview? = null,
    imageScope: String = "",
) {
    val plan = remember(entry.fullInput, loadImage != null) {
        parsePlanInput(entry.fullInput)?.let { if (loadImage == null) imagesAsText(it) else it }
    }
    if (plan == null) {
        ToolRow(entry, result)
        return
    }
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val (label, accent) = when {
        result == null -> "PLAN" to c.approval
        result.isError -> "PLAN REJECTED" to c.disconnected
        else -> "PLAN APPROVED" to c.ready
    }
    CRCard(
        background = c.surface,
        borderColor = accent.copy(alpha = 0.6f),
        padding = PaddingValues(horizontal = m.cardPadH, vertical = m.cardPadV),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Pill(text = label, background = accent.copy(alpha = 0.18f), foreground = accent)
                if (entry.timestamp != null) {
                    Text(formatTimestamp(entry.timestamp), style = CRType.monoTiny, color = c.textDim)
                }
            }
            // The body of an answer: markdown, file links, copy.
            AssistantTextCard(
                TranscriptEntry.AssistantText(entry.id, timestamp = null, text = plan, model = null),
                onFileLink = onFileLink,
                onVerifyPaths = onVerifyPaths,
                loadImage = loadImage,
                onOpenImage = onOpenImage,
                imageScope = imageScope,
            )
            if (result?.isError == true && result.text.isNotBlank()) {
                Text(result.text.trim(), style = CRType.mono, color = c.textDim)
            }
        }
    }
}

/** Without a loader an image would be drawn as an empty gap: its description and path instead. */
internal fun imagesAsText(markdown: String): String = InlineImages.split(markdown).joinToString("\n\n") {
    when (it) {
        is InlineImages.Segment.Text -> it.markdown.trim('\n')
        is InlineImages.Segment.Image -> if (it.alt.isBlank()) it.path else "${it.alt} (${it.path})"
    }
}
