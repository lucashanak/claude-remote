package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.lazy.LazyListScope
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.voice.SpeakerButton
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.util.FileLogger
import com.mikepenz.markdown.compose.LocalOrderedListHandler
import com.mikepenz.markdown.compose.components.CurrentComponentsBridge
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.BulletHandler
import com.mikepenz.markdown.model.DefaultMarkdownAnnotator
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.launch
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

/** Small per-message button that copies [text] to the clipboard, with a brief
 *  check-mark confirmation.
 *
 *  On [rich] content a LONG PRESS opens a second option, "Copy for Slack".
 *  Slack, Teams and Discord drop `<table>` and everything inside it without
 *  inserting any separator, so a copied table lands there as one run-together
 *  string; that variant rewrites tables as aligned text in a code fence, the
 *  one shape those targets render faithfully. See [MarkdownTables]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CopyButton(
    text: String,
    modifier: Modifier = Modifier,
    tint: Color = CRTheme.colors.textDim,
    // When true, also put an HTML flavour on the clipboard (converted from the
    // markdown [text]) so rich targets paste formatted. Off for plain content
    // (user prompts, tool results, thinking) where markdown→HTML is meaningless.
    rich: Boolean = false,
) {
    val richCopy = rememberRichCopy()
    var copied by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1500)
            copied = false
        }
    }
    // plain = the markdown source (readable + reusable). html = the rendered
    // fragment ONLY for rich content; a blank html means plain-only copy — right
    // for user prompts, tool results and thinking where markdown→HTML is
    // meaningless.
    fun copyFormatted() {
        richCopy(text, if (rich) MarkdownHtml.toHtml(text) else "")
        copied = true
    }
    // Both flavours come from ONE transformed source, so a plain paste
    // (⌘⇧V) gets the aligned table too, not just the rich one.
    fun copyForSlack() {
        val flattened = MarkdownTables.alignTablesAsCodeBlocks(text)
        richCopy(flattened, MarkdownHtml.toHtml(flattened))
        copied = true
    }
    Box {
        Box(
            modifier = modifier
                .combinedClickable(
                    onClick = { copyFormatted() },
                    // Long-press is the only extra affordance that costs no room
                    // in a metadata row this tight; plain cards have no second
                    // option so they keep the simple tap.
                    onLongClick = if (rich) ({ menuOpen = true }) else null,
                    role = Role.Button,
                )
                // Desktop opens menus with the RIGHT button, and press-and-hold
                // with a mouse is not something anyone tries. Without this the
                // Slack variant would be unreachable on the platform people
                // actually paste into Slack from. Android never reports a
                // secondary button, so this is inert there.
                .pointerInput(rich) {
                    if (!rich) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                menuOpen = true
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                contentDescription = "Copy message",
                tint = if (copied) CRTheme.colors.ready else tint,
                modifier = Modifier.size(15.dp),
            )
        }
        if (rich) {
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                // A DropdownMenu is a Popup: its own layout root, but the
                // transcript's SelectionContainer reaches it through the
                // inherited locals. Menu labels are nothing anyone wants to
                // select, so keep them out of that registrar entirely rather
                // than risk the cross-root crash described at the table dialog.
                DisableSelection {
                    DropdownMenuItem(
                        text = { Text("Copy formatted", style = CRType.mono) },
                        onClick = { menuOpen = false; copyFormatted() },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy for Slack (tables aligned)", style = CRType.mono) },
                        onClick = { menuOpen = false; copyForSlack() },
                    )
                }
            }
        }
    }
}

/** Pulsing dot shown while a tool call has no result yet. */
@Composable
private fun PendingDot(modifier: Modifier = Modifier) {
    val pulseAlpha = pulseAlpha(active = true, from = 0.35f, to = 1f, periodMs = 900, label = "tool-pending")
    Text(
        "●",
        style = CRType.monoTiny,
        color = CRTheme.colors.working,
        modifier = modifier.alpha(pulseAlpha)
    )
}

/** A stretch of a prompt: typed by the user, or [pasted] as a block Claude Code wrapped in `<pasted_content>`. */
internal data class PromptPart(val text: String, val pasted: Boolean)

private val PASTED = Regex("""<pasted_content(?:\s[^<>]*)?>([\s\S]*?)</pasted_content>""")

/** The prompt as shown: without the `<pasted_content>` tags. Only a complete pair counts, anything else is the user's text. */
internal fun promptParts(text: String): List<PromptPart> {
    val out = mutableListOf<PromptPart>()
    fun add(part: String, pasted: Boolean) {
        if (part.isNotBlank()) out += PromptPart(part.trim('\n', '\r'), pasted)
    }
    var cursor = 0
    for (m in PASTED.findAll(text)) {
        add(text.substring(cursor, m.range.first), pasted = false)
        add(m.groupValues[1], pasted = true)
        cursor = m.range.last + 1
    }
    if (cursor == 0) return listOf(PromptPart(text, pasted = false))
    add(text.substring(cursor), pasted = false)
    return out
}

/** Prompt text; long pasted prompts (logs, stack traces) collapse to the first 10 lines so they don't dominate the
 *  conversation. */
@Composable
private fun ColumnScope.PromptText(text: String, stateKey: String) {
    val lines = remember(text) { text.lines() }
    val collapsible = lines.size > 12
    var expanded by rememberSaveable(stateKey) { mutableStateOf(false) }
    RichBody(if (collapsible && !expanded) lines.take(10).joinToString("\n") else text)
    if (collapsible) {
        Text(
            if (expanded) "▲ show less" else "▼ show all (${lines.size} lines)",
            style = CRType.monoTiny,
            color = CRTheme.colors.accent,
            modifier = Modifier
                .align(Alignment.End)
                .clickable { expanded = !expanded }
                .padding(top = 2.dp)
        )
    }
}

@Composable
internal fun UserPromptCard(entry: TranscriptEntry.UserPrompt) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.End
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                // Bordered on purpose: prompts and final answers are the TURN
                // ANCHORS the eye scans for — they get frames, the working
                // middle stays flat (user feedback after trying fill-only).
                .background(c.tintAccent, RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 14.dp, bottomEnd = 4.dp))
                .border(1.dp, c.accent.copy(alpha = 0.35f), RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 14.dp, bottomEnd = 4.dp))
                .padding(horizontal = m.cardPadH, vertical = m.cardPadV)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Pill(text = "USER", background = c.tintAccent, foreground = c.accent)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (entry.timestamp != null) {
                        Text(
                            formatTimestamp(entry.timestamp),
                            style = CRType.monoTiny,
                            color = c.textDim
                        )
                    }
                    CopyButton(entry.text, modifier = Modifier.size(26.dp), tint = c.accent)
                }
            }
            Spacer(Modifier.height(4.dp))
            val parts = remember(entry.text) { promptParts(entry.text) }
            parts.forEachIndexed { i, part ->
                if (!part.pasted) PromptText(part.text, "${entry.id}#$i")
                else Column(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp).leftAccentBar(c.accent.copy(alpha = 0.5f), 2.dp).padding(start = 10.dp)
                ) {
                    Text("pasted text", style = CRType.monoTiny, color = c.textDim)
                    PromptText(part.text, "${entry.id}#$i")
                }
            }
        }
    }
}

@Composable
internal fun SlashCommandRow(entry: TranscriptEntry.SlashCommand) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .background(c.surface2, RoundedCornerShape(6.dp))
                .padding(horizontal = m.cardPadH, vertical = 4.dp)
        ) {
            Text(
                // A local shell command comes as `!git status`.
                "${if (entry.name.startsWith("!")) "" else "/"}${entry.name}${if (entry.args.isNotBlank()) " ${entry.args}" else ""}",
                style = CRType.mono,
                color = c.accent
            )
        }
    }
}

/**
 * Assistant text. Intermediate messages render flat (no chrome) — they're
 * part of the working middle. The turn's FINAL answer ([framed] = true) gets
 * a card frame: together with the user bubble it forms the pair of turn
 * anchors the eye scans for. Metadata (model · time, copy, speaker) sits in
 * a quiet hairline row under the body either way.
 *
 * An `isError` record (rate limit, overloaded, transport failure) is written
 * in the assistant's own voice but is not an answer, so it takes the error
 * chrome instead — red border and an API ERROR pill — and never the
 * authoritative frame, whatever [framed] says.
 */
@Composable
internal fun AssistantTextCard(
    entry: TranscriptEntry.AssistantText,
    framed: Boolean = false,
    onFileLink: ((String) -> Unit)? = null,
    onVerifyPaths: (suspend (List<String>) -> Set<String>)? = null,
    /** Fetches an image Claude chose to show; null disables inline images. */
    loadImage: ServerImageLoader? = null,
    onOpenImage: OpenImagePreview? = null,
    /** Separates sessions in the image cache (see InlineImageCache). */
    imageScope: String = "",
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val frameModifier = when {
        entry.isError -> Modifier
            .background(c.disconnected.copy(alpha = 0.12f), RoundedCornerShape(m.cardRadius))
            .border(1.dp, c.disconnected.copy(alpha = 0.4f), RoundedCornerShape(m.cardRadius))
            .padding(horizontal = m.cardPadH, vertical = m.cardPadV)
        framed -> Modifier
            .background(c.surface2, RoundedCornerShape(m.cardRadius))
            .border(1.dp, c.border, RoundedCornerShape(m.cardRadius))
            .padding(horizontal = m.cardPadH, vertical = m.cardPadV)
        else -> Modifier.padding(vertical = 2.dp)
    }
    Column(modifier = Modifier.fillMaxWidth().then(frameModifier)) {
        if (entry.isError) {
            Pill(
                text = "API ERROR",
                background = c.disconnected.copy(alpha = 0.18f),
                foreground = c.disconnected,
            )
            Spacer(Modifier.height(4.dp))
        }
        // Ask the server which of the mentioned paths are real files before
        // offering any of them as a link; until it answers, nothing is linkified.
        val candidates = remember(entry.text) {
            detectFilePathCandidates(entry.text).map { it.path }.distinct()
        }
        var verifiedPaths by remember(entry.text) { mutableStateOf(emptySet<String>()) }
        if (onVerifyPaths != null && onFileLink != null && candidates.isNotEmpty()) {
            LaunchedEffect(entry.text) {
                verifiedPaths = try { onVerifyPaths(candidates) } catch (_: Exception) { emptySet() }
            }
        }
        // Images Claude wrote as `![alt](/path.png)` render in place; the text
        // around them keeps the normal markdown body. Without a loader (or with
        // no image in the message) this is exactly the old single RichBody.
        val segments = remember(entry.text, loadImage != null) {
            if (loadImage == null) null
            // Unchanged ⇒ the old single RichBody, byte for byte. Changed
            // without any image segment still counts: an embedded image was
            // rewritten as text so its table/list/quote stays one block.
            else InlineImages.split(entry.text).takeIf { it != listOf(InlineImages.Segment.Text(entry.text)) }
        }
        val onCard = framed && !entry.isError
        if (segments == null || loadImage == null) {
            RichBody(entry.text, onFileLink = onFileLink, verifiedPaths = verifiedPaths, onCard = onCard)
        } else {
            segments.forEach { segment ->
                when (segment) {
                    is InlineImages.Segment.Text -> if (segment.markdown.isNotBlank()) {
                        RichBody(segment.markdown, onFileLink = onFileLink, verifiedPaths = verifiedPaths, onCard = onCard)
                    }
                    is InlineImages.Segment.Image -> InlineImage(
                        alt = segment.alt,
                        path = segment.path,
                        cacheKey = InlineImageCache.key(imageScope, entry.id, segment.path),
                        load = loadImage,
                        onOpen = onOpenImage,
                        onFileLink = onFileLink,
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
        ) {
            val meta = listOfNotNull(
                entry.model,
                entry.timestamp?.let { formatTimestamp(it) }
            ).joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = CRType.monoTiny,
                    color = c.textDim.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // Large text shortens this, never the buttons after it.
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            CopyButton(entry.text, modifier = Modifier.size(22.dp), tint = c.textDim.copy(alpha = 0.7f), rich = true)
            SpeakerButton(
                text = entry.text,
                modifier = Modifier.size(24.dp),
                tint = c.textDim.copy(alpha = 0.7f),
            )
        }
    }
}

/** Flat collapsed thinking row — no card chrome, it's secondary detail. */
@Composable
internal fun ThinkingCard(entry: TranscriptEntry.AssistantThinking) {
    val c = CRTheme.colors
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (expanded) "▼ thinking" else "▶ thinking",
                style = CRType.monoTiny,
                color = c.textDim
            )
            if (expanded) {
                CopyButton(entry.text, modifier = Modifier.size(24.dp))
            }
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            Text(
                entry.text,
                style = CRType.mono,
                color = c.textDim,
                modifier = Modifier.padding(start = 12.dp)
            )
        }
    }
}

/**
 * The tool's name as drawn. Never blank: a tool row whose name slot is empty
 * is an unreadable row, and the name is the one thing we always know.
 */
internal fun toolDisplayName(name: String): String = name.trim().ifBlank { "tool" }

/**
 * The summary as drawn, or null when there is nothing to say. Null rather
 * than a placeholder: the row then gives the whole line to the name instead of
 * claiming arguments we did not see.
 */
internal fun toolSummaryOrNull(summary: String): String? =
    summary.trim().takeIf { it.isNotEmpty() }

/**
 * Compact one-line tool row: category glyph · name · summary · status.
 * Borderless — tool calls are secondary detail, only an error result gets
 * card emphasis. Expanded reveals input + result indented under the row.
 */
@Composable
internal fun ToolRow(
    entry: TranscriptEntry.ToolCall,
    result: TranscriptEntry.ToolResult?
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val errorTint = result?.isError == true
    val categoryTint = toolCategoryTint(entry.name, c)
    val displayName = toolDisplayName(entry.name)
    val summary = toolSummaryOrNull(entry.inputSummary)

    val rowContent: @Composable () -> Unit = {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "●",
                    style = CRType.monoTiny,
                    color = if (errorTint) c.disconnected else categoryTint,
                    modifier = Modifier.padding(end = 6.dp)
                )
                Text(
                    displayName,
                    style = CRType.mono,
                    maxLines = 1,
                    overflow = if (summary == null) TextOverflow.Clip else TextOverflow.Ellipsis,
                    color = if (errorTint) c.disconnected else c.text,
                    // With no summary the name takes the line, so a long name
                    // can still be read (and scrolled) rather than clipped by
                    // an empty neighbour that owns the width.
                    modifier = if (summary == null) Modifier.weight(1f).horizontalScroll(rememberScrollState())
                    else Modifier.atMostHalfTheRow().padding(end = 8.dp)
                )
                if (summary != null) {
                    Text(
                        summary,
                        style = CRType.mono,
                        maxLines = 1,
                        color = c.textDim,
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState())
                    )
                }
                if (!result?.images.isNullOrEmpty()) ImageCountMark(result!!.images.size)
                if (result == null) {
                    PendingDot(modifier = Modifier.padding(start = 4.dp))
                } else if (errorTint) {
                    Text(
                        "!",
                        style = CRType.monoTiny,
                        color = c.disconnected,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
            if (expanded) {
                ToolExpandedDetail(entry, result)
            }
        }
    }

    if (errorTint) {
        CRCard(
            background = c.disconnected.copy(alpha = 0.08f),
            borderColor = c.disconnected.copy(alpha = 0.4f),
            padding = PaddingValues(horizontal = m.cardPadH, vertical = 2.dp)
        ) { rowContent() }
    } else {
        Box(Modifier.padding(horizontal = 4.dp)) { rowContent() }
    }
}

/** An `mcp__…` name can be wider than a phone: half the row stays for what the call does. */
private fun Modifier.atMostHalfTheRow(): Modifier = layout { measurable, constraints ->
    val max = if (constraints.hasBoundedWidth) constraints.maxWidth / 2 else constraints.maxWidth
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

@Composable
private fun ToolExpandedDetail(
    entry: TranscriptEntry.ToolCall,
    result: TranscriptEntry.ToolResult?
) {
    val c = CRTheme.colors
    val errorTint = result?.isError == true
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 2.dp, bottom = 4.dp)
    ) {
        when (entry.name) {
            "Edit" -> EditDiffBlock(entry.fullInput)
            "Write" -> WriteDiffBlock(entry.fullInput)
            else -> if (entry.fullInput.isNotBlank()) IndentedMono(entry.fullInput)
        }
        if (result != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                if (errorTint) "error" else "result",
                style = CRType.monoTiny,
                color = if (errorTint) c.disconnected else c.textDim,
                modifier = Modifier.padding(bottom = 2.dp)
            )
            ToolResultBody(result, imageBaseName(entry)) { IndentedMono(it, error = errorTint) }
        }
    }
}

/**
 * A run of consecutive tool calls collapsed to ONE summary row:
 * `⚙ 14 tools · 6×Read 4×Bash 3×Edit ✓`. Errors surface as a red count,
 * a still-running call as a pulsing dot. Tap toggles the full row list.
 * Collapsed by default — the group is working noise, not content.
 */
@Composable
internal fun ToolGroupBlock(
    calls: List<TranscriptEntry.ToolCall>,
    results: Map<String, TranscriptEntry.ToolResult>
) {
    val c = CRTheme.colors
    // Key on the first call id: stable while the group grows during streaming.
    var expanded by rememberSaveable(calls.first().id) { mutableStateOf(false) }
    val pending = calls.any { results[it.toolUseId] == null }
    val errorCount = calls.count { results[it.toolUseId]?.isError == true }
    val breakdown = remember(calls) {
        val counts = calls.groupingBy { it.name }.eachCount()
            .entries.sortedByDescending { it.value }
        val shown = counts.take(4).joinToString(" ") { "${it.value}×${it.key}" }
        if (counts.size > 4) "$shown …" else shown
    }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 4.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (expanded) "▼" else "▶",
                style = CRType.monoTiny,
                color = c.textDim,
                modifier = Modifier.padding(end = 6.dp)
            )
            Text(
                "⚙ ${calls.size} tools",
                style = CRType.mono,
                color = c.text,
                modifier = Modifier.padding(end = 8.dp)
            )
            Text(
                breakdown,
                style = CRType.monoTiny,
                maxLines = 1,
                color = c.textDim,
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState())
            )
            when {
                pending -> PendingDot(modifier = Modifier.padding(start = 4.dp))
                errorCount > 0 -> Text(
                    "$errorCount!",
                    style = CRType.monoTiny,
                    color = c.disconnected,
                    modifier = Modifier.padding(start = 4.dp)
                )
                else -> Text(
                    "✓",
                    style = CRType.monoTiny,
                    color = c.ready,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
        }
        if (expanded) {
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(start = 12.dp)
            ) {
                for (call in calls) {
                    ToolRow(call, results[call.toolUseId])
                }
            }
        }
    }
}

/**
 * Subagent launch (Task/Agent tool) as a purple LEFT ACCENT BAR block — no
 * box chrome; borders are reserved for needs-attention states. Description is
 * the headline, with a running pulse until the result lands and a short tail
 * of the agent's final report once it does. Tap for full input/result detail.
 */
@Composable
internal fun AgentCard(
    entry: TranscriptEntry.ToolCall,
    result: TranscriptEntry.ToolResult?,
) {
    val c = CRTheme.colors
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val running = result == null
    val isError = result?.isError == true
    val accent = if (isError) c.disconnected else c.modePlan
    // The bar is drawn (drawBehind), not laid out: an IntrinsicSize.Min row
    // would query intrinsics of horizontalScroll descendants in the expanded
    // detail — drawing sidesteps intrinsic measurement entirely and always
    // spans the full block height.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(vertical = 2.dp)
            .leftAccentBar(accent, width = 3.dp)
            .padding(start = 11.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "⚡",
                    style = CRType.mono,
                    color = accent,
                    modifier = Modifier.padding(end = 6.dp)
                )
                Text(
                    entry.inputSummary.ifBlank { entry.name },
                    style = CRType.cardTitle,
                    color = c.text,
                    maxLines = 2,
                    modifier = Modifier.weight(1f)
                )
                when {
                    running -> PendingDot(modifier = Modifier.padding(start = 4.dp))
                    isError -> Text("!", style = CRType.monoTiny, color = c.disconnected, modifier = Modifier.padding(start = 4.dp))
                    else -> Text("✓", style = CRType.monoTiny, color = c.ready, modifier = Modifier.padding(start = 4.dp))
                }
            }
            if (running) {
                Text("running…", style = CRType.monoTiny, color = c.textDim, modifier = Modifier.padding(top = 2.dp))
            } else if (!expanded) {
                val tail = remember(result.text) { agentResultTail(result.text) }
                if (tail.isNotBlank()) {
                    Text(
                        tail,
                        style = CRType.monoTiny,
                        color = c.textDim,
                        maxLines = 2,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            if (expanded) {
                ToolExpandedDetail(entry, result)
            }
        }
    }
}

/**
 * Last meaningful lines of a subagent result for the collapsed preview.
 * Background-agent spawn results lead with plumbing (output_file path,
 * "Do NOT read the transcript…", agent id) — skip those, the user wants
 * the agent's actual conclusion.
 */
private fun agentResultTail(text: String): String =
    text.lines()
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .filterNot {
            // Best-effort, case-insensitive: if the spawn-result wording ever
            // drifts, the worst case is boilerplate reappearing in a preview.
            it.startsWith("output_file:", ignoreCase = true) ||
                it.startsWith("agentId:", ignoreCase = true) ||
                it.startsWith("Do not ", ignoreCase = true) ||
                it.startsWith("The agent is working", ignoreCase = true)
        }
        .takeLast(2)
        .joinToString("\n")

/**
 * Prominent card for Claude's AskUserQuestion tool call: shows each question's
 * header/question with a numbered list of options. When the paired tool_result
 * is present, shows the chosen answer(s) (the result content as-is — Claude
 * writes the selected label(s) there). When still unanswered, hints the user
 * to answer in the terminal where the real TUI widget lives.
 */
@Composable
internal fun AskUserQuestionCard(
    entry: TranscriptEntry.ToolCall,
    result: TranscriptEntry.ToolResult?,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val questions = remember(entry.fullInput) { parseAskUserQuestions(entry.fullInput) }
    // The user dismissed the question: the result is an error, not an answer.
    val declined = result?.isError == true
    val accent = when {
        declined -> c.textDim
        result != null -> c.ready
        else -> c.approval
    }
    CRCard(
        background = c.surface,
        borderColor = accent.copy(alpha = 0.6f),
        padding = PaddingValues(horizontal = m.cardPadH, vertical = m.cardPadV),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Pill(
                    text = when {
                        declined -> "NOT ANSWERED"
                        result != null -> "ANSWERED"
                        else -> "CLAUDE ASKS"
                    },
                    background = accent.copy(alpha = 0.18f),
                    foreground = accent,
                )
                if (entry.timestamp != null) {
                    Text(formatTimestamp(entry.timestamp), style = CRType.monoTiny, color = c.textDim)
                }
            }
            if (questions.isEmpty()) {
                // Fallback: couldn't parse the expected shape — show the
                // summary, or say so. A blank summary here used to render a
                // card with nothing but the CLAUDE ASKS pill in it.
                Text(
                    toolSummaryOrNull(entry.inputSummary)
                        ?: "The question text isn't in the transcript.",
                    style = CRType.bodyDim,
                    color = c.text,
                )
            } else {
                questions.forEach { q ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (q.header.isNotBlank()) {
                            Text(q.header, style = CRType.cardTitle, color = accent)
                        }
                        if (q.question.isNotBlank()) {
                            Text(q.question, style = CRType.bodyDim, color = c.text)
                        }
                        q.options.forEachIndexed { idx, opt ->
                            val line = buildString {
                                append("${idx + 1}. ")
                                append(opt.label)
                                if (opt.description.isNotBlank()) append(" — ${opt.description}")
                            }
                            Text(line, style = CRType.mono, color = c.textDim)
                        }
                        // FIX E: surface multiSelect hint when true.
                        if (q.multiSelect) {
                            Text("(select multiple)", style = CRType.monoTiny, color = c.textDim)
                        }
                    }
                }
            }
            if (result != null && declined) {
                Text(result.text.trim(), style = CRType.mono, color = c.textDim)
            } else if (result != null) {
                // FIX E: extract just the answer value(s) from the verbose tool_result
                // text. Claude writes e.g. `User has answered your questions: "q"="a". …`
                // Pull out all `="<value>"` portions; fall back to the trimmed raw text.
                val rawAnswer = result.text.trim()
                val answer = extractAskAnswers(rawAnswer).ifBlank { rawAnswer }
                if (answer.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text("Answer", style = CRType.monoTiny, color = c.textDim)
                    Text(answer, style = CRType.mono, color = c.ready)
                }
            } else {
                Text(
                    "Answer in the terminal view.",
                    style = CRType.monoTiny,
                    color = c.textDim,
                )
            }
        }
    }
}

@Composable
internal fun ToolResultCard(entry: TranscriptEntry.ToolResult) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val lines = entry.text.lines()
    // Tail, not head: the interesting part of command output (exit status,
    // error message, summary line) is at the END.
    val preview = lines.takeLast(3).joinToString("\n")
    val hasMore = lines.size > 3 || entry.images.isNotEmpty()

    val body: @Composable () -> Unit = {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(enabled = hasMore) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (entry.isError) {
                    Pill(
                        text = "ERROR",
                        background = c.disconnected.copy(alpha = 0.18f),
                        foreground = c.disconnected
                    )
                } else {
                    Text("result", style = CRType.monoTiny, color = c.textDim)
                }
                Spacer(Modifier.width(6.dp))
                if (hasMore) {
                    Text(
                        if (expanded) "▼" else "▶",
                        style = CRType.monoTiny,
                        color = c.textDim
                    )
                }
                Spacer(Modifier.weight(1f))
                if (entry.images.isNotEmpty()) ImageCountMark(entry.images.size)
                CopyButton(entry.text, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.height(4.dp))
            if (!expanded && lines.size > 3) {
                Text(
                    "(${lines.size - 3} earlier lines — tap to expand)",
                    style = CRType.monoTiny,
                    color = c.textDim
                )
            }
            if (expanded) ToolResultBody(entry, "image") { MonospaceBlock(it) } else MonospaceBlock(preview)
        }
    }

    if (entry.isError) {
        // Errors keep the bordered card — border = needs attention.
        CRCard(
            background = c.disconnected.copy(alpha = 0.12f),
            borderColor = c.disconnected.copy(alpha = 0.4f),
            padding = PaddingValues(horizontal = m.cardPadH, vertical = 6.dp),
            modifier = Modifier.padding(start = 16.dp)
        ) { body() }
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp)
                .leftAccentBar(c.border, width = 2.dp)
                .padding(start = 10.dp)
        ) { body() }
    }
}

/** Collapsed length of a system note's body before it needs expanding. */
private const val SYSTEM_NOTE_PREVIEW = 500

/**
 * What a system note shows: the body when it fits, else a preview plus the
 * number of characters hidden behind the tap. The old code silently cut at
 * [SYSTEM_NOTE_PREVIEW] with no affordance, which matters most for the one
 * note the user actually wants to read — the post-compaction summary, which
 * IS the earlier half of the conversation and runs to several thousand
 * characters.
 */
internal fun systemNoteBody(text: String, expanded: Boolean): Pair<String, Int> {
    val hidden = (text.length - SYSTEM_NOTE_PREVIEW).coerceAtLeast(0)
    return if (expanded || hidden == 0) text to hidden else text.take(SYSTEM_NOTE_PREVIEW) to hidden
}

@Composable
internal fun SystemNoteRow(entry: TranscriptEntry.SystemNote) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val (shown, hidden) = systemNoteBody(entry.text, expanded)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface.copy(alpha = 0.4f), RoundedCornerShape(4.dp))
            .border(1.dp, c.border.copy(alpha = 0.3f), RoundedCornerShape(4.dp))
            .clickable(enabled = hidden > 0) { expanded = !expanded }
            .padding(horizontal = m.cardPadH, vertical = 4.dp)
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "system · ${entry.subtype}",
                    style = CRType.monoTiny,
                    color = c.textDim
                )
                if (entry.text.isNotBlank()) {
                    CopyButton(entry.text, modifier = Modifier.size(22.dp))
                }
            }
            if (shown.isNotBlank()) {
                Text(
                    shown,
                    style = CRType.mono,
                    color = c.textDim
                )
            }
            if (hidden > 0) {
                Text(
                    if (expanded) "▲ show less" else "▼ +$hidden more characters",
                    style = CRType.monoTiny,
                    color = c.accent,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

/** Is this marker one that [ASTNode.parent] consumed as its own delimiter, rather than text that looks like one? */
private fun ASTNode.isDelimiterOfItsParent(): Boolean {
    val p = parent ?: return false
    val length = when (p.type) {
        MarkdownElementTypes.EMPH -> 1
        MarkdownElementTypes.STRONG, GFMElementTypes.STRIKETHROUGH -> 2
        else -> return false
    }
    return startOffset - p.startOffset < length || p.endOffset - endOffset < length
}

/**
 * Draws what the markdown library has no case for and silently drops: a lone `~` ("~5 minut", `~/kod`), `$`, a tag
 * (`List<String>`), a mail autolink, half of `m[0][1]`, an image (which left a hole in its size). Literal `*` and `_`
 * go through here too, because the library prints either as `*` and so turned `__init__` into `**init**`. It is asked
 * inside inline code as well.
 */
internal val ChatMarkdownAnnotator = DefaultMarkdownAnnotator { content, node ->
    when (node.type) {
        GFMTokenTypes.TILDE, GFMTokenTypes.DOLLAR, MarkdownTokenTypes.EMPH, MarkdownTokenTypes.HTML_TAG,
        MarkdownTokenTypes.EMAIL_AUTOLINK, MarkdownTokenTypes.BAD_CHARACTER -> {
            if (!node.isDelimiterOfItsParent()) {
                append(withoutRemoteFileLinks(content.substring(node.startOffset, node.endOffset)))
            }
            true
        }
        // Not only what InlineImages rewrote: a prompt does not go through it, and its pattern does not know every image.
        MarkdownElementTypes.IMAGE -> {
            val target = node.firstInside(MarkdownElementTypes.LINK_DESTINATION)
            val alt = node.firstInside(MarkdownElementTypes.LINK_TEXT)
            append(withoutRemoteFileLinks(
                if (target == null) node.sourceIn(content)
                else InlineImages.asText(
                    alt?.sourceIn(content).orEmpty().removeSurrounding("[", "]"),
                    target.sourceIn(content).removeSurrounding("<", ">"),
                ),
            ))
            true
        }
        MarkdownElementTypes.FULL_REFERENCE_LINK -> {
            val isLink = node.isDefinedReference(content)
            if (!isLink) append(withoutRemoteFileLinks(node.sourceIn(content)))
            !isLink
        }
        else -> false
    }
}

private fun ASTNode.firstInside(wanted: IElementType): ASTNode? =
    children.firstNotNullOfOrNull { if (it.type == wanted) it else it.firstInside(wanted) }

private val ZERO_ITEM = Regex("""^\s*0[.)]\s""", RegexOption.MULTILINE)

/**
 * The numbers of ordered lists as [text] has them. The library counts every list from 1, so a list continued behind a
 * code block started over and "do number 2" meant another item. Items that all say `1.` are counted, as markdown does.
 */
internal fun listNumbers(text: String, asWritten: Boolean = false): BulletHandler {
    val fromZero = ZERO_ITEM.containsMatchIn(text)
    return BulletHandler { _, bullet, index ->
        val source = bullet?.trim()?.toString().orEmpty()
        val number = source.dropLast(1).toIntOrNull()
        if (asWritten && number != null) return@BulletHandler "$source "
        val shown = if (number == null || (number == 1 && index > 0 && !fromZero)) index + 1 else number
        "$shown${source.takeLast(1).ifEmpty { "." }} "
    }
}

/** Columns the container (a list item) indents this node by; its later lines carry that indent in the source. */
private fun MarkdownComponentModel.indent(): Int =
    node.startOffset - (content.lastIndexOf('\n', (node.startOffset - 1).coerceAtLeast(0)) + 1).coerceAtMost(node.startOffset)

/**
 * Render a chunk of markdown using multiplatform-markdown-renderer.
 * Typography and colors use CRTheme tokens. [onCard]: the text lies on a surface2 card, where a code block needs
 * another background to show where it ends.
 */
@Composable
internal fun RichBody(
    text: String,
    onFileLink: ((String) -> Unit)? = null,
    verifiedPaths: Set<String> = emptySet(),
    onCard: Boolean = false,
    /** A document: every number of a list is shown as it stands, also a `1.` in the middle (a date). */
    writtenNumbers: Boolean = false,
) {
    val c = CRTheme.colors
    val mono = FontFamily.Monospace
    val body = CRType.bodyDim.copy(
        lineHeight = CRType.bodyDim.fontSize * 1.15f,
    )
    if (remember(text) { tooCostlyForMarkdown(text) }) {
        Text(text, style = body, color = c.text)
        return
    }
    val codeBackground = if (onCard) c.bg else c.surface2
    val codeStyle = CRType.monoTiny
    val typography = com.mikepenz.markdown.m3.markdownTypography(
        h1 = CRType.sectionH.copy(fontWeight = FontWeight.Bold, fontSize = CRType.xl),
        h2 = CRType.sectionH.copy(fontWeight = FontWeight.Bold, fontSize = CRType.lg),
        h3 = CRType.sectionH.copy(fontWeight = FontWeight.Bold),
        h4 = CRType.sectionH.copy(fontWeight = FontWeight.Bold),
        h5 = CRType.sectionH.copy(fontWeight = FontWeight.Bold),
        h6 = CRType.sectionH.copy(fontWeight = FontWeight.Bold),
        text = body,
        paragraph = body,
        quote = body.copy(fontStyle = androidx.compose.ui.text.font.FontStyle.Italic),
        code = codeStyle,
        inlineCode = codeStyle,
        list = body,
        ordered = body,
        bullet = body,
        link = body.copy(
            color = c.accent,
            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline
        )
    )
    val padding = com.mikepenz.markdown.model.markdownPadding(
        block = 2.dp,
        list = 2.dp,
        indentList = 12.dp
    )
    val colors = com.mikepenz.markdown.m3.markdownColor(
        text = c.text,
        codeText = c.working,
        inlineCodeText = c.working,
        linkText = c.accent,
        codeBackground = codeBackground,
        inlineCodeBackground = codeBackground,
        dividerColor = c.border.copy(alpha = 0.4f)
    )
    // When the caller can act on file links, rewrite paths Claude mentioned into
    // markdown links carrying REMOTE_FILE_SCHEME and intercept them below.
    val content = remember(text, onFileLink != null, verifiedPaths) {
        val glyphs = taskListToGlyphs(text)
        if (onFileLink != null) linkifyRemoteFilePaths(glyphs, verifiedPaths) else glyphs
    }
    val platformUriHandler = LocalUriHandler.current
    val uriHandler = remember(onFileLink, platformUriHandler) {
        object : UriHandler {
            override fun openUri(uri: String) {
                // The target of a `[label]: /path` line may have become a file link itself.
                val path = if (onFileLink != null) serverPathOfLink(withoutRemoteFileLinks(uri)) else null
                if (onFileLink != null && path != null) {
                    onFileLink(path)
                    return
                }
                // Claude writes targets the system refuses (`https://a.cz/{id}`), and nobody above a tap catches that.
                try {
                    platformUriHandler.openUri(uri)
                } catch (e: Exception) {
                    FileLogger.log("Chat", "link not opened: ${e::class.simpleName}")
                }
            }
        }
    }
    // Claude hands over a file by dropping the bare path in a fence, so code blocks need their own clickable
    // rendering: markdown injected into a fence would show up as literal `[x](crfile://x)` text.
    val codeBlock: @Composable ColumnScope.(MarkdownComponentModel) -> Unit = { model ->
        CodeBlockWithFileLinks(
            fenceInnerText(model.content.substring(model.node.startOffset, model.node.endOffset), model.indent()),
            verifiedPaths,
            onFileLink,
            codeBackground,
        )
    }
    // The library's default block-quote renderer only shows the FIRST paragraph of a multi-paragraph quote — the rest
    // of a quoted email/message silently vanished (only the greeting line showed). Render the full quote ourselves:
    // strip one level of '>' markers and run the inner text back through Markdown() behind a left accent bar, with the
    // same components, so that a quote inside the quote (and its tables and code) is drawn the same way.
    lateinit var components: MarkdownComponents
    // Every markdown pass of the message goes through here, so that none loses what the flavour and annotator put back.
    val markdown: @Composable (String) -> Unit = { source ->
        Markdown(
            content = source,
            colors = colors,
            typography = typography,
            padding = padding,
            flavour = ChatMarkdownFlavour,
            annotator = ChatMarkdownAnnotator,
            components = components,
        )
    }
    val blockQuote: @Composable ColumnScope.(MarkdownComponentModel) -> Unit = { model ->
        val lines = model.content.substring(model.node.startOffset, model.node.endOffset).lines()
        val inner = lines.joinToString("\n") { it.replace(QUOTE_MARKER, "") }.trim()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .leftAccentBar(c.textDim.copy(alpha = 0.6f), 2.dp)
                .padding(start = 10.dp)
        ) {
            markdown(inner)
        }
    }
    components = com.mikepenz.markdown.compose.components.markdownComponents(
        table = { model -> CRMarkdownTable(model) },
        codeFence = codeBlock,
        codeBlock = codeBlock,
        blockQuote = blockQuote,
        linkDefinition = { model ->
            with(CurrentComponentsBridge) { linkDefinition(model) } // remembers the target for the links
            if (!model.node.isUsedDefinition(model.content)) markdown("\\" + dropIndent(model.node.sourceIn(model.content), model.indent()).trimStart())
        },
        custom = { type, model ->
            // A block of HTML has no renderer in the library, which dropped it with everything written inside.
            if (type == MarkdownElementTypes.HTML_BLOCK) {
                val source = model.content.substring(model.node.startOffset, model.node.endOffset)
                Text(withoutRemoteFileLinks(dropIndent(source, model.indent())), style = body, color = c.text)
            }
        },
    )
    CompositionLocalProvider(
        LocalUriHandler provides uriHandler,
        LocalOrderedListHandler provides remember(text) { listNumbers(text, writtenNumbers)},
    ) {
        markdown(content)
    }
}

private val QUOTE_MARKER = Regex("^\\s*>\\s?")

internal data class MarkdownTableCells(
    val header: List<String>,
    val body: List<List<String>>,
)

/**
 * Split a pipe table's source into display cells.
 *
 * The cell rules are [MarkdownTables.splitCells]'s, not a second copy of them:
 * the card had grown its own `splitRow`/`cleanCell` pair that split on every
 * `|` — so an escaped `\|` inside a cell shifted the whole row one column to
 * the right — and left `[text](url)` untouched, so links rendered as raw
 * markdown in the grid. The clipboard path already handled both, and the two
 * had no business disagreeing about the same table.
 */
internal fun parseMarkdownTable(
    raw: String,
    split: (String) -> List<String> = MarkdownTables::splitCells,
): MarkdownTableCells {
    val sepRegex = Regex("^:?-{2,}:?$")
    val rows = raw.lines()
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .map(split)
    val sepIndex = rows.indexOfFirst { row -> row.isNotEmpty() && row.all { sepRegex.matches(it) } }
    return when {
        sepIndex > 0 -> MarkdownTableCells(rows[sepIndex - 1], rows.drop(sepIndex + 1))
        rows.isNotEmpty() -> MarkdownTableCells(rows[0], rows.drop(1))
        else -> MarkdownTableCells(emptyList(), emptyList())
    }
}

/** The table a piece was cut out of: its columns line up with the other pieces, and zoomed it is all there. */
internal val LocalWikiTable = androidx.compose.runtime.staticCompositionLocalOf<WikiTable?> { null }

/** The most rows of a cut table shown at once when zoomed. */
internal const val ZOOM_ROWS = 300

/** A raw table cell as text, its links tappable. */
private fun tableCellText(raw: String, linkColor: Color): AnnotatedString = buildAnnotatedString {
    val style = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
    for (piece in MarkdownTables.inlinePieces(raw)) {
        if (piece.url == null) append(piece.text) else withLink(LinkAnnotation.Url(piece.url, style)) { append(piece.text) }
    }
}

/**
 * Custom renderer for GitHub-style pipe tables: wraps cell text (no ellipsis) and
 * is horizontally scrollable with fixed, aligned per-column widths so full text and
 * all columns stay reachable on a narrow phone screen.
 */
@Composable
private fun CRMarkdownTable(model: com.mikepenz.markdown.compose.components.MarkdownComponentModel) {
    val c = CRTheme.colors
    val raw = model.content.substring(model.node.startOffset, model.node.endOffset)

    val parsed = remember(raw) { parseMarkdownTable(raw, MarkdownTables::splitRawCells) }

    // Defensive fallback: nothing parseable -> plain monospace text.
    if (parsed.header.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.surface2, RoundedCornerShape(4.dp))
                .horizontalScroll(rememberScrollState())
        ) {
            Text(
                raw,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                style = CRType.mono,
                color = c.text
            )
        }
        return
    }

    val cleanedHeader = remember(parsed, c.accent) { parsed.header.map { tableCellText(it, c.accent) } }
    val cleanedBody = remember(parsed, c.accent) { parsed.body.map { row -> row.map { tableCellText(it, c.accent) } } }
    val numCols = (listOf(cleanedHeader) + cleanedBody).maxOf { it.size }

    val whole = LocalWikiTable.current
    val measure = whole?.measure
    val measureRows = remember(measure, c.accent) { measure?.map { row -> row.map { tableCellText(it, c.accent) } } }

    var expanded by remember { mutableStateOf(false) }

    // Inline: tap to expand, drag to horizontally scroll. Compose disambiguates tap vs drag.
    // BoxWithConstraints (OUTSIDE the horizontalScroll — the scroll makes width
    // unbounded) exposes the real available width so the grid can use wide
    // columns on desktop instead of the phone-narrow 30-char/240dp cap that made
    // desktop tables render as a cramped left sliver.
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = true }
    ) {
        val availableWidth = maxWidth
        Row {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState())
            ) {
                TableGrid(
                    header = cleanedHeader,
                    body = cleanedBody,
                    numCols = numCols,
                    availableWidth = availableWidth,
                    measureRows = measureRows,
                )
            }
            // Subtle hint that the table opens fullscreen when tapped; beside the grid, not over its header.
            Text(
                "⤢",
                modifier = Modifier.padding(4.dp),
                style = CRType.bodyDim,
                color = c.textDim
            )
        }
    }

    // A dialog gets the platform's own handler again, which knows nothing of server files. And what a link opens lies in
    // the window below, so the dialog makes way for it.
    val outer = LocalUriHandler.current
    val closing = remember(outer) {
        object : UriHandler {
            override fun openUri(uri: String) { expanded = false; outer.openUri(uri) }
        }
    }
    if (expanded) {
        // of a cut table: all of it, or this many rows from this piece on
        val from = whole?.let { minOf(it.from, maxOf(0, it.rows.size - ZOOM_ROWS)) } ?: 0
        val zoomHeader = remember(whole, cleanedHeader) { whole?.header?.map { tableCellText(it, c.accent) } ?: cleanedHeader }
        val zoomBody = remember(whole, cleanedBody) {
            whole?.rows?.subList(from, minOf(whole.rows.size, from + ZOOM_ROWS))?.map { row -> row.map { tableCellText(it, c.accent) } } ?: cleanedBody
        }
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(modifier = Modifier.fillMaxSize(), color = c.bg) {
                // The dialog's OWN selection scope. A Dialog inherits
                // composition locals from its call site, so without this the
                // Texts below register with the transcript's SelectionContainer
                // out in the main window — a registrar whose selectables would
                // then span two layout roots. The first selection sorts them,
                // Compose maps one root's coordinates into the other's, and
                // NodeCoordinator.findCommonAncestor kills the frame with
                // "layouts are not part of the same hierarchy". On desktop that
                // surfaces as Compose's modal Error dialog, which blocks the
                // EDT and freezes the whole app.
                SelectionContainer {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // Title bar out of the selection scope: the table cells
                        // are what people copy, and a drag on ✕ should close the
                        // dialog rather than start a selection.
                        DisableSelection {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (whole == null || whole.rows.size <= ZOOM_ROWS) "Tabulka" else "Řádky ${from + 1}–${from + zoomBody.size} z ${whole.rows.size}",
                                    style = CRType.cardTitle, color = c.text,
                                )
                                Spacer(Modifier.weight(1f))
                                Text(
                                    "✕",
                                    modifier = Modifier
                                        .clickable { expanded = false }
                                        .padding(8.dp),
                                    style = CRType.cardTitle,
                                    color = c.text
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                        ) {
                            CompositionLocalProvider(LocalUriHandler provides closing) {
                                TableGrid(
                                    header = zoomHeader,
                                    body = zoomBody,
                                    numCols = maxOf(numCols, zoomHeader.size, zoomBody.maxOfOrNull { it.size } ?: 0),
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableGrid(
    header: List<AnnotatedString>,
    body: List<List<AnnotatedString>>,
    numCols: Int,
    availableWidth: androidx.compose.ui.unit.Dp = 0.dp,
    modifier: Modifier = Modifier,
    /** The column widths are of these rows and the header instead of the body's. */
    measureRows: List<List<AnnotatedString>>? = null,
) {
    val c = CRTheme.colors

    fun cellAt(row: List<AnnotatedString>, i: Int): AnnotatedString = row.getOrElse(i) { AnnotatedString("") }

    // On a wide surface (desktop) let columns grow so long cells don't wrap into
    // a cramped sliver; on a phone keep the tight cap + horizontal scroll.
    val wide = availableWidth > 600.dp
    val colMax = if (wide) 560.dp else 240.dp
    val cellStyle = CRType.bodyDim

    // Measured, not guessed from the number of characters: the text size and the bold header decide whether a word fits.
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val density = LocalDensity.current
    val colWidths: List<androidx.compose.ui.unit.Dp> = remember(header, body, measureRows, numCols, colMax, density, measurer) {
        fun width(text: AnnotatedString, bold: Boolean) = measurer.measure(
            text,
            if (bold) cellStyle.copy(fontWeight = FontWeight.Bold) else cellStyle,
            softWrap = false,
            density = density,
        ).size.width
        (0 until numCols).map { i ->
            // The widest cell is among the longest ones; measuring every cell of a long table would cost a frame.
            val longest = (measureRows ?: body).map { cellAt(it, i) }.distinct().sortedByDescending { it.length }.take(12)
            val px = maxOf(width(cellAt(header, i), true), longest.maxOfOrNull { width(it, false) } ?: 0)
            with(density) { px.toDp() + 17.dp }.coerceIn(48.dp, colMax)
        }
    }
    val totalWidth = colWidths.fold(0.dp) { acc, w -> acc + w }
    val dividerColor = c.border.copy(alpha = 0.4f)

    @Composable
    fun TableRow(cells: List<AnnotatedString>, bold: Boolean, background: Color) {
        Row(modifier = Modifier.width(totalWidth).background(background)) {
            for (i in 0 until numCols) {
                Text(
                    cellAt(cells, i),
                    modifier = Modifier
                        .width(colWidths[i])
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    style = cellStyle,
                    color = c.text,
                    fontWeight = if (bold) FontWeight.Bold else null,
                    softWrap = true
                )
            }
        }
    }

    Box(modifier = modifier) {
        Column(modifier = Modifier.width(totalWidth)) {
            TableRow(header, bold = true, background = c.surface2)
            Box(Modifier.width(totalWidth).height(1.dp).background(dividerColor))
            for (row in body) {
                TableRow(row, bold = false, background = Color.Transparent)
                Box(Modifier.width(totalWidth).height(1.dp).background(dividerColor))
            }
        }
    }
}

// GitHub task-list items (`- [ ]` / `- [x]`) render as plain bullets in the
// markdown lib — the checkbox marker is dropped, so done/todo is lost. Rewrite
// them to a bullet carrying a checkbox glyph so the state stays visible. Skip
// lines inside fenced code blocks (a `- [ ]` there is literal code, not a task).
private val TASK_ITEM_REGEX = Regex("""^(\s*)[-*] \[([ xX])] (.*)$""")
private fun taskListToGlyphs(text: String): String {
    if (!text.contains("[ ]") && !text.contains("[x]") && !text.contains("[X]")) return text
    var inFence = false
    return text.lineSequence().joinToString("\n") { line ->
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) { inFence = !inFence; return@joinToString line }
        if (inFence) return@joinToString line
        TASK_ITEM_REGEX.matchEntire(line)?.let { m ->
            val (indent, mark, rest) = m.destructured
            val box = if (mark.equals("x", ignoreCase = true)) "☑" else "☐"
            "$indent- $box $rest"
        } ?: line
    }
}

@Composable
private fun MonospaceBlock(text: String) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface2, RoundedCornerShape(4.dp))
            .horizontalScroll(rememberScrollState())
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = CRType.mono,
            color = c.text
        )
    }
}

/** Takes up to [columns] columns of indentation off every line after the first (a tab reaches the next multiple of 4). */
private fun dropIndent(text: String, columns: Int): String {
    if (columns == 0) return text
    return text.lines().mapIndexed { i, line ->
        var cut = 0
        var at = 0
        while (i > 0 && at < columns && cut < line.length && (line[cut] == ' ' || line[cut] == '\t')) {
            at = if (line[cut] == '\t') (at / 4 + 1) * 4 else at + 1
            cut++
        }
        line.substring(cut)
    }.joinToString("\n")
}

/**
 * Strips the ``` / ~~~ delimiter lines (and any language tag) off a fence, and the [indent] a list item put before
 * each of its lines, so that copied code does not start two spaces in.
 */
internal fun fenceInnerText(source: String, indent: Int = 0): String {
    val raw = dropIndent(source, indent)
    val lines = raw.lines()
    if (lines.isEmpty()) return raw
    var from = 0
    var to = lines.size
    val first = lines.first().trimStart()
    if (first.startsWith("```") || first.startsWith("~~~")) from = 1
    if (to > from) {
        val last = lines[to - 1].trimStart()
        if (last.startsWith("```") || last.startsWith("~~~")) to--
    }
    return lines.subList(from, to).joinToString("\n").trimEnd()
}

/**
 * A fenced/indented code block whose confirmed file paths are tappable. Same
 * monospace chrome as [MonospaceBlock]; only verified spans get decorated, so an
 * ordinary snippet looks exactly as it did before.
 */
@Composable
private fun CodeBlockWithFileLinks(
    text: String,
    verifiedPaths: Set<String>,
    onFileLink: ((String) -> Unit)?,
    background: Color,
) {
    val c = CRTheme.colors
    val accent = c.accent
    val annotated = remember(text, verifiedPaths, onFileLink) {
        if (onFileLink == null || verifiedPaths.isEmpty()) {
            AnnotatedString(text)
        } else {
            buildAnnotatedString {
                var cursor = 0
                for (m in detectFilePathCandidates(text).filter { it.path in verifiedPaths }) {
                    if (m.start < cursor) continue
                    append(text.substring(cursor, m.start))
                    withLink(
                        LinkAnnotation.Clickable(
                            tag = m.path,
                            linkInteractionListener = { onFileLink(m.path) },
                        )
                    ) {
                        withStyle(
                            SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
                        ) { append(text.substring(m.start, m.end)) }
                    }
                    cursor = m.end
                }
                append(text.substring(cursor))
            }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(4.dp))
            .horizontalScroll(rememberScrollState())
    ) {
        Text(
            annotated,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = CRType.mono,
            color = c.text,
        )
    }
}

@Composable
internal fun IndentedMono(text: String, error: Boolean = false) {
    val c = CRTheme.colors
    val border = if (error) c.disconnected.copy(alpha = 0.6f) else c.border.copy(alpha = 0.5f)
    Row(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .heightIn(min = 16.dp)
                .background(border)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(start = 8.dp, top = 2.dp, bottom = 2.dp)
        ) {
            Text(
                text,
                style = CRType.mono,
                color = if (error) c.disconnected else c.textDim
            )
        }
    }
}

/**
 * Rounded vertical accent bar along the start edge, drawn rather than laid
 * out — drawBehind needs no intrinsic measurement, so it composes safely with
 * horizontalScroll descendants and always spans the block's full height.
 */
private fun Modifier.leftAccentBar(color: Color, width: androidx.compose.ui.unit.Dp): Modifier =
    drawBehind {
        drawRoundRect(
            color = color,
            size = androidx.compose.ui.geometry.Size(width.toPx(), size.height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(width.toPx() / 2)
        )
    }

/**
 * Map tool name to a category tint color from CRTheme.
 * Read tools → tintGreen, Write/Edit → tintOrange, Bash/exec → tintPurple,
 * others → tintAccent.
 */
private fun toolCategoryTint(name: String, c: com.clauderemote.ui.theme.CRColorScheme): Color =
    when (name.lowercase()) {
        "read", "ls", "glob", "grep", "find", "search" -> c.tintGreen
        "write", "create", "multiedit" -> c.tintOrange
        "edit", "str_replace_editor", "str_replace_based_edit_tool" -> c.tintOrange
        "bash", "execute", "run", "shell", "cmd" -> c.tintPurple
        "todowrite", "todoread" -> c.tintYellow
        else -> c.tintAccent
    }.let {
        // Return the base signal color (not the 15% tint) for text/pill foreground.
        // The caller wraps it in .copy(alpha=0.18f) for the bg tint as needed.
        // But here we return the full-alpha signal color for legibility.
        when (name.lowercase()) {
            "read", "ls", "glob", "grep", "find", "search" -> c.ready
            "write", "create", "multiedit" -> c.approval
            "edit", "str_replace_editor", "str_replace_based_edit_tool" -> c.approval
            "bash", "execute", "run", "shell", "cmd" -> c.modePlan
            "todowrite", "todoread" -> c.working
            else -> c.accent
        }
    }

