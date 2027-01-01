package com.clauderemote.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.SlashCommand
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.StatusIndicator
import com.clauderemote.ui.components.color
import com.clauderemote.ui.components.label
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.ui.theme.LocalCRTerminalView
import kotlinx.coroutines.launch




@Composable
internal fun JumpToLatestPill(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    // Drawn over the terminal, and shown exactly while output arrives (see TerminalOverlays).
    TerminalOverlays.Covering()
    val c = CRTheme.colors
    Pill(
        text = "Jump to latest ↓",
        background = c.accent,
        foreground = c.accentInk,
        modifier = modifier
            .padding(bottom = 12.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
    )
}

// ---------------------------------------------------------------------------
// CRTopBar
// ---------------------------------------------------------------------------

@Composable
internal fun CRTopBar(
    activeSession: ClaudeSession?,
    sessionActivities: Map<String, com.clauderemote.model.SessionActivity>,
    hasMultiple: Boolean,
    wideMode: Boolean,
    tabs: List<ClaudeSession>,
    allSessions: Map<String, List<SessionItem>>,
    activeTabId: String?,
    invertColors: Boolean,
    terminalView: CRTerminalView,
    latencyMs: Long?,
    /**
     * Two-letter tag for the account this session runs under (see
     * ClaudeAccount.initials). Lives in the TOP bar, not the transcript status
     * bar, because that one only renders in Chat view — in Raw view the user
     * had no way to tell which login they were on.
     */
    accountLabel: String? = null,
    /** Chip fill for the account tag; null falls back to the theme surface. */
    accountColor: androidx.compose.ui.graphics.Color? = null,
    /**
     * Tapping the account tag switches account. Null leaves it a plain indicator
     * (single account, or no switch handler) so it never looks tappable when it
     * isn't. The indicator and the action are the same control on purpose —
     * "which account am I on" and "change it" are one intent.
     */
    onAccountClick: (() -> Unit)? = null,
    contextPercent: Int?,
    gitStatus: com.clauderemote.model.GitStatus?,
    sessionUsagePercent: Int?,
    weekUsagePercent: Int?,
    compactMode: Boolean,
    showControlBar: Boolean,
    onMenuOpen: () -> Unit,
    onTabSwitch: (String) -> Unit,
    onTabClose: (String) -> Unit,
    onNewTab: () -> Unit,
    onAttachRemote: ((com.clauderemote.model.RemoteSession) -> Unit)?,
    onToggleInvertColors: (() -> Unit)?,
    onTerminalViewChange: ((CRTerminalView) -> Unit)?,
    onToggleCompact: () -> Unit,
    onToggleControlBar: () -> Unit,
    onMoreMenu: () -> Unit,
    onOpenDrawer: () -> Unit,
    /**
     * Keyboard mode: about two thirds of the height, smaller buttons, and the
     * usage figures side by side instead of stacked — the same content in the
     * one row of chrome that mode keeps.
     */
    slim: Boolean = false,
    /** The voice assistant's microphone; null hides it. */
    onDictate: (() -> Unit)? = null,
    /** The Jarvis button (tap: Jarvis, long press / right click: [onVelin]); null hides it. */
    onJarvis: (() -> Unit)? = null,
    onVelin: (() -> Unit)? = null,
    /**
     * The active session is a priority one: a ★ after the title. Only an indicator — the title row opens the drawer, and
     * a 28 dp target in it would be easy to hit by mistake; the toggle is in the "…" menu and the session's context menu.
     */
    priority: Boolean = false,
    /** The side panel is hidden: brings it back; null = it is shown or there is none. */
    onShowSidebar: (() -> Unit)? = null,
    /** Model id of the session's newest answer, see [liveModel]. */
    liveModelId: String? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val barHeight = if (slim) (m.rowHeight * 0.66f).coerceAtLeast(30.dp) else m.rowHeight
    val btn = if (slim) 28.dp else 36.dp
    // three lines of a large font are higher than the bar
    val metricsInRow = LocalDensity.current.fontScale >= 1.3f

    Surface(
        color = c.surface,
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth().height(barHeight)
    ) {
        BoxWithConstraints {
        val barWidth = maxWidth
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!wideMode) {
                IconButton(onClick = onMenuOpen, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.Menu, "Sessions", tint = c.textDim, modifier = Modifier.size(20.dp))
                }
            } else if (onShowSidebar != null) {
                IconButton(onClick = onShowSidebar, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.Menu, "Ukázat seznam sessions", tint = c.textDim, modifier = Modifier.size(20.dp))
                }
            }

            // Session title — tapping opens the slide-in SessionDrawer — and the
            // informational chips (usage, latency, account, model, git branch).
            // The buttons around them are measured first, so nothing here can push
            // one off the screen; the title keeps its minimum and the chips get the
            // rest, up to 210 dp, and scroll in it.
            val titleText = activeSession?.tabTitle ?: ""
            TitleAndChips(
                title = titleText,
                minTitle = if (barWidth < 360.dp) 72.dp else 96.dp,
                modifier = Modifier.weight(1f),
                titleRow = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { if (hasMultiple && !wideMode) onOpenDrawer() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (activeSession != null) {
                        val activity = sessionActivities[activeSession.id]
                        val dotColor = activityDotColor(activity, activeSession.status)
                        Box(modifier = Modifier.size(8.dp).background(dotColor, CircleShape))
                    }
                    Text(
                        titleText,
                        style = CRType.cardTitle,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (priority) Text("★", style = CRType.bodyDim, color = c.working, maxLines = 1, softWrap = false)
                    if (hasMultiple && !wideMode) {
                        // the crumb bar has the count too; here the title needs the width more
                        if (barWidth >= 480.dp) Text("(${tabs.size})", style = CRType.monoTiny, color = c.textDim, maxLines = 1, softWrap = false)
                        if (barWidth >= 360.dp) Text("▾", style = CRType.bodyDim, color = c.textDim, maxLines = 1, softWrap = false)
                    }
                }
                },
                chips = {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Usage mini bars FIRST — this is the metric the user most wants
                    // always visible. The cluster is width-capped + horizontally
                    // scrollable, so whatever comes last scrolls off when cramped;
                    // a long git branch used to push the usage off-screen entirely
                    // (visible on a `main` session, gone on `ci/supabase-auto-migrate`).
                    // Order = priority: usage, then latency, model, and git branch
                    // last (widest + most variable → it's the one that scrolls away).
                    if (contextPercent != null || sessionUsagePercent != null || weekUsagePercent != null) {
                        // Stacked they need ~3 text lines of height, which the slim
                        // bar and a large font don't have; side by side they cost width instead.
                        if (slim || metricsInRow) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
                                if (contextPercent != null) MiniBar("Ctx", contextPercent)
                                if (sessionUsagePercent != null) MiniBar("5h", sessionUsagePercent)
                                if (weekUsagePercent != null) MiniBar("Wk", weekUsagePercent)
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
                                if (contextPercent != null) MiniBar("Ctx", contextPercent)
                                if (sessionUsagePercent != null) MiniBar("5h", sessionUsagePercent)
                                if (weekUsagePercent != null) MiniBar("Wk", weekUsagePercent)
                            }
                        }
                    }

                    // Latency
                    if (latencyMs != null) {
                        val latColor = when {
                            latencyMs < 100 -> c.ready
                            latencyMs < 300 -> c.working
                            else -> c.disconnected
                        }
                        Text("${latencyMs}ms", style = CRType.monoTiny, color = latColor,
                            modifier = Modifier.padding(horizontal = 4.dp))
                    }

                    // Account tag — which login this session runs Claude under, and
                    // the shortcut to change it. Matches ModelChip's pill so the two
                    // read as the same class of control.
                    if (!accountLabel.isNullOrBlank()) {
                        // Filled with the account's own colour rather than tinted text:
                        // at two glyphs a coloured outline reads as decoration, while a
                        // solid chip is identifiable at a glance without being read.
                        val fill = accountColor ?: c.surface2
                        Text(
                            accountLabel,
                            style = CRType.pill,
                            color = if (accountColor != null) inkOn(fill) else c.accent,
                            maxLines = 1,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .clip(CircleShape)
                                .background(fill)
                                .then(
                                    if (onAccountClick != null) {
                                        Modifier.clickable { onAccountClick() }
                                    } else {
                                        Modifier
                                    }
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    // Active model chip
                    if (activeSession != null) {
                        ModelChip(modelLabel(activeSession, liveModelId))
                    }

                    // Git status chip (branch + dirty/ahead/behind) — only for git
                    // repos. LAST: the branch name is the widest, most variable chip,
                    // so it's the one that scrolls off when the cluster is cramped.
                    if (gitStatus != null) {
                        GitChip(gitStatus)
                    }
                }
                },
            )

            // Terminal view toggle (Raw / Transcript) — a single button showing
            // the CURRENT view; tapping flips it. Replaces the wider two-segment
            // Segmented switch to free horizontal space. Accent color reads as
            // active/tappable. Compact/control-bar toggles now live in the ⋮ menu.
            if (onTerminalViewChange != null) {
                TextButton(
                    onClick = {
                        onTerminalViewChange(if (terminalView == CRTerminalView.Raw) CRTerminalView.Transcript else CRTerminalView.Raw)
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.defaultMinSize(minWidth = 1.dp),
                ) {
                    Text(if (terminalView == CRTerminalView.Raw) "Raw" else "Chat", color = c.accent, style = CRType.bodyDim, maxLines = 1, softWrap = false)
                }
            }

            // Invert colors (sunlight-readable)
            if (onToggleInvertColors != null) {
                IconButton(onClick = onToggleInvertColors, modifier = Modifier.size(btn)) {
                    Text(
                        if (invertColors) "☾" else "☀",
                        style = MaterialTheme.typography.titleMedium,
                        color = c.textDim
                    )
                }
            }

            if (onDictate != null) {
                IconButton(onClick = onDictate, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.Mic, contentDescription = "Diktovat", tint = c.textDim, modifier = Modifier.size(18.dp))
                }
            }

            if (onJarvis != null) {
                JarvisButton(onJarvis = onJarvis, onVelin = onVelin, tint = c.textDim, size = btn, iconSize = 18.dp)
            }

            // More menu
            IconButton(onClick = onMoreMenu, modifier = Modifier.size(btn)) {
                Text("⋮", style = MaterialTheme.typography.titleMedium, color = c.textDim)
            }
        }
        }
    }
}

/**
 * [titleRow] (the session's [title] with its marks) and [chips] side by side. A title that needs more than the space left
 * by the chips still gets [minTitle] for its text; the chips take at most 210 dp of the rest.
 */
@Composable
private fun TitleAndChips(
    title: String,
    minTitle: Dp,
    modifier: Modifier,
    titleRow: @Composable () -> Unit,
    chips: @Composable () -> Unit,
) {
    val measurer = rememberTextMeasurer()
    Layout(content = { Box { titleRow() }; Box { chips() } }, modifier = modifier) { (row, chipRow), constraints ->
        val width = constraints.maxWidth
        val text = measurer.measure(title, CRType.cardTitle, maxLines = 1, softWrap = false).size.width
        // all of the row but the part of its text over the minimum
        val reserved = row.maxIntrinsicWidth(constraints.maxHeight) - (text - minTitle.roundToPx()).coerceAtLeast(0)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val chipsAt = chipRow.measure(loose.copy(maxWidth = (width - reserved).coerceIn(0, minOf(width, 210.dp.roundToPx()))))
        val titleAt = row.measure(loose.copy(minWidth = width - chipsAt.width, maxWidth = width - chipsAt.width))
        val height = maxOf(titleAt.height, chipsAt.height)
        layout(width, height) {
            titleAt.placeRelative(0, (height - titleAt.height) / 2)
            chipsAt.placeRelative(width - chipsAt.width, (height - chipsAt.height) / 2)
        }
    }
}

// ---------------------------------------------------------------------------
// CrumbBar (spec §6.3)
// ---------------------------------------------------------------------------

@Composable
internal fun CrumbBar(
    session: ClaudeSession,
    /** Place among the open tabs; the arrows step through them and go round at the ends. */
    index: Int,
    total: Int,
    onOpenDrawer: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    /** Shown as a mini badge — this row is where the old status row's pill went. */
    activity: SessionActivity? = null,
    /** Fingers, not a mouse: the arrows are larger. */
    touch: Boolean = isMobile,
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val c = CRTheme.colors
    val narrow = maxWidth < 480.dp
    val arrow = if (touch) 36.dp else 24.dp
    // The larger arrows take their room from the padding around them and, on the smallest screens, from the badge's word.
    val tight = touch && maxWidth / LocalDensity.current.fontScale < 240.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(c.bg)
            .padding(start = 10.dp, end = if (touch) 0.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Sessions button
        Row(
            modifier = Modifier
                .background(c.surface, RoundedCornerShape(6.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onOpenDrawer() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(Icons.Default.Menu, if (narrow) "Sessions" else null, tint = c.textDim, modifier = Modifier.size(if (narrow) 16.dp else 12.dp))
            if (!narrow) Text("Sessions", style = CRType.monoTiny, color = c.textDim, maxLines = 1)
        }

        // Server : folder · alias; a phone has no room for the server
        val folderName = session.folder.trimEnd('/').substringAfterLast('/').ifBlank { session.folder }
        Text(
            buildAnnotatedString {
                fun part(text: String, color: Color) = withStyle(SpanStyle(color = color)) { append(text) }
                if (!narrow) {
                    part(session.server.name, c.textDim)
                    part(":", c.border)
                }
                part(folderName, c.text)
                if (session.alias.isNotBlank()) {
                    part(" · ", c.border)
                    part(session.alias, c.accent)
                }
            },
            style = CRType.mono,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        // Status, in the space this row already had free. It used to cost a whole
        // row of its own (StatusRow) to show one pill. Idle shows nothing — it is
        // the resting state, and a badge that never changes reads as noise.
        val status = activity.toCRStatus()
        if (status != CRStatus.Idle) MiniStatusBadge(status, dotOnly = tight)

        // Prev / counter / next. A single open tab has nowhere to step to.
        val many = total > 1
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (touch) 0.dp else 6.dp)) {
            IconButton(onClick = onPrev, enabled = many, modifier = Modifier.size(arrow)) {
                Icon(Icons.Default.KeyboardArrowLeft, "Previous session", tint = if (many) c.textDim else c.border, modifier = Modifier.size(14.dp))
            }
            Text("${index + 1}/$total", style = CRType.monoTiny, color = c.textDim, maxLines = 1, softWrap = false)
            IconButton(onClick = onNext, enabled = many, modifier = Modifier.size(arrow)) {
                Icon(Icons.Default.KeyboardArrowRight, "Next session", tint = if (many) c.textDim else c.border, modifier = Modifier.size(14.dp))
            }
        }
    }
}

// ---------------------------------------------------------------------------
// MiniStatusBadge — the session's activity, small enough to share a row
// ---------------------------------------------------------------------------

@Composable
private fun MiniStatusBadge(status: CRStatus, dotOnly: Boolean) {
    val tint = status.color()
    val name = status.label()
    Row(
        modifier = (if (dotOnly) Modifier.semantics { contentDescription = name } else Modifier)
            .background(tint.copy(alpha = 0.10f), RoundedCornerShape(999.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(6.dp).background(tint, CircleShape))
        if (!dotOnly) Text(name, style = CRType.monoTiny, color = tint, maxLines = 1, softWrap = false)
    }
}

private fun SessionActivity?.toCRStatus(): CRStatus = when (this) {
    SessionActivity.WORKING -> CRStatus.Working
    SessionActivity.WAITING_FOR_INPUT -> CRStatus.Ready
    SessionActivity.APPROVAL_NEEDED -> CRStatus.Approval
    SessionActivity.IDLE -> CRStatus.Idle
    SessionActivity.DISCONNECTED -> CRStatus.Disconnected
    null -> CRStatus.Idle
}

// ---------------------------------------------------------------------------
// SpecialKeysRow (spec §6.3 CRITICAL)
// ---------------------------------------------------------------------------

/**
 * Readable text colour for a filled chip. Picked from luminance rather than
 * hardcoded dark, so a colour set later (or a light theme accent) can't end up
 * as pale-on-pale.
 */
internal fun inkOn(background: androidx.compose.ui.graphics.Color): androidx.compose.ui.graphics.Color {
    val l = 0.2126f * background.red + 0.7152f * background.green + 0.0722f * background.blue
    return if (l > 0.55f) androidx.compose.ui.graphics.Color(0xFF0B1220)
    else androidx.compose.ui.graphics.Color(0xFFF8FAFC)
}
