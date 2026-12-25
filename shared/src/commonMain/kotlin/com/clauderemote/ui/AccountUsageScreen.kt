package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.AccountUsage
import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.SshServer
import com.clauderemote.model.UsageBucket
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Every login's rate-limit standing in one place: the 5h window, the weekly
 * limit and the per-model caps (Fable), per account, per server.
 *
 * Why a screen of its own rather than more chips: the chips can only ever show
 * the ACTIVE session's login, so the other seats — the whole point of running
 * several — were invisible. Deciding which account to start work under is
 * exactly the moment you want all of them side by side.
 *
 * Fetch policy: one shot per account on open and on explicit refresh, never a
 * poll loop. The usage endpoint's quota belongs to the account and is shared
 * with the OMC statusline, so putting every listed login on a timer would trip
 * 429s for the seat the user is actually working under (see
 * UsageService.fetchRateLimitsOnce). Between fetches this renders whatever the
 * running pollers have published.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountUsageScreen(
    servers: List<SshServer>,
    sessionOrchestrator: SessionOrchestrator,
    accountColorStorage: com.clauderemote.storage.AccountColorStorage,
    onBack: () -> Unit,
    /** Opens the accounts screen of that server (id), where a lapsed login can be renewed. */
    onManageAccounts: ((serverId: String) -> Unit)? = null,
    /**
     * Opens the per-SESSION dashboard, which is now the second page: its bars
     * only ever describe the active session's login, so with several seats
     * provisioned this screen is the one that answers "how much is left".
     */
    onSessionUsage: (() -> Unit)? = null,
    /**
     * The tab a limit reset of (server id, slug — null = default login) would be typed into: an ACTIVE tab running
     * under that login, or null (then the card says to open one).
     */
    resetTarget: (String, String?) -> com.clauderemote.model.ClaudeSession? = { _, _ -> null },
    /**
     * Types `/limit-reset` into that tab (checked again at that moment) and shows it; Claude Code then asks for the
     * confirmation itself. Takes the tab and the login's slug; returns null when typed, else why nothing was typed.
     */
    onUseReset: ((com.clauderemote.model.ClaudeSession, String?) -> String?)? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val buckets by sessionOrchestrator.usageBuckets.collectAsState()
    val fiveHourFallback by sessionOrchestrator.sessionUsagePercents.collectAsState()
    val weekFallback by sessionOrchestrator.weekUsagePercents.collectAsState()
    val limitResets by sessionOrchestrator.limitResets.collectAsState()
    // The login whose "Použít reset" was tapped: (key, target tab or null, its resets) — the confirmation dialog.
    var resetAsk by remember { mutableStateOf<Triple<ClaudeAccount, com.clauderemote.model.ClaudeSession?, com.clauderemote.model.LimitResets>?>(null) }
    var resetRefused by remember { mutableStateOf<String?>(null) }

    var page by remember { mutableStateOf(UsagePage()) }
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var refreshedAt by remember { mutableStateOf<Long?>(null) }
    var reloadKey by remember { mutableStateOf(0) }

    // One server: its accounts first, then the numbers as each account answers — a slow seat must not hide the fast
    // ones. One account after another: the endpoint's quota and the server's SSH channels are shared.
    suspend fun read(serverId: String) {
        val accounts = try {
            sessionOrchestrator.listClaudeAccounts(serverId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        page = page.answered(serverId, accounts)
        for (account in accounts) {
            val slug = if (account.isDefault) null else account.slug
            if (!sessionOrchestrator.refreshAccountUsage(serverId, slug)) page = page.fetchFailed(serverId)
        }
    }
    // The servers side by side, so an unreachable one holds up nobody else.
    LaunchedEffect(reloadKey, servers.map { it.id }) {
        loading = true
        page = page.started(servers)
        coroutineScope { servers.forEach { s -> launch { read(s.id) } } }
        refreshedAt = System.currentTimeMillis()
        loading = false
    }

    Scaffold(
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = c.surface,
                    titleContentColor = c.text,
                    navigationIconContentColor = c.textDim,
                ),
                title = { Text("Usage podle účtů", style = CRType.cardTitle) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zpět", tint = c.textDim)
                    }
                },
                actions = {
                    if (loading) {
                        CircularProgressIndicator(
                            modifier = Modifier.padding(horizontal = 15.dp).size(18.dp),
                            strokeWidth = 2.dp,
                            color = c.accent,
                        )
                    } else {
                        IconButton(onClick = { reloadKey++ }) {
                            Icon(Icons.Default.Refresh, "Obnovit", tint = c.textDim)
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = m.sectionPad, vertical = m.sectionTopGap),
            verticalArrangement = Arrangement.spacedBy(m.cardGap),
        ) {
            if (servers.isEmpty()) {
                CRCard {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Žádné účty k zobrazení.", style = CRType.cardTitle, color = c.text)
                        Text(
                            "Účty se čtou přes živé připojení k serveru — připoj se a zkus obnovit.",
                            style = CRType.bodyDim, color = c.textDim,
                        )
                    }
                }
            }

            // Group by server so a multi-server setup stays readable; a single
            // server (the common case) just renders one flat list.
            page.servers.forEach { server ->
                val serverId = server.serverId
                if (page.servers.size > 1) {
                    Text(
                        server.serverName.uppercase(),
                        style = CRType.sectionH,
                        color = c.textDim,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (server.read == ServerUsage.Read.LOADING && server.accounts.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.accent)
                        Text("Načítám účty z ${server.serverName}…", style = CRType.bodyDim, color = c.textDim)
                    }
                }
                if (server.read == ServerUsage.Read.NO_ANSWER) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${server.serverName}: neodpověděl", style = CRType.bodyDim, color = c.working, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            page = page.loading(serverId)
                            scope.launch { read(serverId) }
                        }) { Text("Zkusit znovu", color = c.accent) }
                    }
                }
                val accents = remember(server.accounts) { usageColors(server, accountColorStorage) }
                server.accounts.map { AccountUsage(serverId, server.serverName, it) }.forEach { row ->
                    val key = sessionOrchestrator.usageKeyFor(
                        serverId,
                        if (row.account.isDefault) null else row.account.slug,
                    )
                    AccountUsageCard(
                        account = row.account,
                        accentColor = accents[row.account.slug],
                        buckets = buckets[key].orEmpty(),
                        fiveHourFallback = fiveHourFallback[key],
                        weekFallback = weekFallback[key],
                        onManageAccounts = onManageAccounts?.let { open -> { open(serverId) } },
                        resets = limitResets[key],
                        onUseReset = if (onUseReset == null) null else { r ->
                            resetAsk = Triple(row.account, resetTarget(serverId, if (row.account.isDefault) null else row.account.slug), r)
                        },
                    )
                }
            }

            if (page.hasAccounts) {
                Text(
                    buildString {
                        append(refreshedAt?.let { "Aktualizováno " + clockTime(it) } ?: "Načítám…")
                        if (page.partial) {
                            // Say so out loud: a silently stale number here is
                            // worse than no number, because it drives a decision
                            // about which seat to burn.
                            append(" · některé účty se nepodařilo obnovit (limit endpointu nebo offline server) — " +
                                "zobrazené hodnoty mohou být starší")
                        }
                    },
                    style = CRType.bodyDim,
                    color = if (page.partial) c.working else c.textDim,
                )
            }

            // The old first page, now reachable from here: tokens and cost of the
            // ACTIVE session's server and the context of the open sessions, a
            // different question from "which of my seats still has room".
            if (onSessionUsage != null) {
                TextButton(
                    onClick = onSessionUsage,
                    contentPadding = PaddingValues(horizontal = 0.dp),
                ) { Text("Usage serveru aktivní session →", color = c.accent) }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    resetAsk?.let { (account, target, resets) ->
        LimitResetDialog(
            account = account, target = target, resets = resets,
            onConfirm = { t ->
                resetAsk = null
                resetRefused = onUseReset?.invoke(t, if (account.isDefault) null else account.slug)
            },
            onDismiss = { resetAsk = null },
        )
    }
    resetRefused?.let { why ->
        AlertDialog(
            onDismissRequest = { resetRefused = null },
            containerColor = c.surface,
            title = { Text("Reset limitů", style = CRType.cardTitle, color = c.text) },
            text = { Text(why, style = CRType.bodyDim, color = c.text) },
            confirmButton = { TextButton(onClick = { resetRefused = null }) { Text("OK", color = c.accent) } },
        )
    }
}

/**
 * The confirmation before "Použít reset": the app never claims a reset itself (the claim API is internal and not
 * verified). It types `/limit-reset` into a session of that login, and Claude Code asks "Use a …? Yes / No" there —
 * the reset is spent only when the user answers yes in that dialog.
 */
@Composable
private fun LimitResetDialog(
    account: ClaudeAccount,
    target: com.clauderemote.model.ClaudeSession?,
    resets: com.clauderemote.model.LimitResets,
    onConfirm: (com.clauderemote.model.ClaudeSession) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = CRTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        title = { Text("Reset limitů — ${account.label}", style = CRType.cardTitle, color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val next = resets.next
                if (next != null) {
                    Text(
                        "Další v pořadí: " + (if (next.full) "plný reset (5h, týden i Fable)" else "Fable reset (5h a Fable, týden ne)") +
                            (next.endsAtMs?.let { " · platí do ${resetDate(it)}" } ?: ""),
                        style = CRType.bodyDim, color = c.text,
                    )
                }
                if (target == null) {
                    Text(
                        "Pod tímhle účtem teď není připojená session, která čeká na vstup bez otevřeného dialogu. " +
                            "Otevři nebo uvolni nějakou a zkus to znovu.",
                        style = CRType.bodyDim, color = c.working,
                    )
                } else {
                    Text(
                        "Do session „${target.alias.ifBlank { target.tmuxSessionName }}“ napíšu /limit-reset. Reset se spotřebuje, " +
                            "až když ho v dialogu Claude Code potvrdíš — tam ho můžeš i odmítnout. Použitý reset nejde vrátit.",
                        style = CRType.bodyDim, color = c.text,
                    )
                }
            }
        },
        confirmButton = {
            if (target != null) {
                TextButton(onClick = { onConfirm(target) }) { Text("Napsat /limit-reset", color = c.accent) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Zrušit", color = c.textDim) } },
    )
}

/** `10. 12. 23:00`, with the year when it is not this one: when a limit reset expires, in local time. */
internal fun resetDate(epochMs: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), nowMs: Long = System.currentTimeMillis()): String {
    val at = java.time.Instant.ofEpochMilli(epochMs).atZone(zone)
    val sameYear = at.year == java.time.Instant.ofEpochMilli(nowMs).atZone(zone).year
    return "${at.dayOfMonth}. ${at.monthValue}." + (if (sameYear) "" else " ${at.year}") +
        " %02d:%02d".format(at.hour, at.minute)
}

@Composable
private fun AccountUsageCard(
    account: ClaudeAccount,
    accentColor: com.clauderemote.ui.theme.CRAccent?,
    buckets: List<UsageBucket>,
    fiveHourFallback: Int?,
    weekFallback: Int?,
    onManageAccounts: (() -> Unit)?,
    resets: com.clauderemote.model.LimitResets? = null,
    onUseReset: ((com.clauderemote.model.LimitResets) -> Unit)? = null,
    nowMs: Long = System.currentTimeMillis(),
) {
    val c = CRTheme.colors
    val expiryDays = account.loginExpiresInDays(nowMs)
    // The endpoint is the better source; the chips' values (statusline scrape or
    // an earlier poll) stand in until it answers, so the card is never blank for
    // an account that has been used this session.
    val shown = if (buckets.isNotEmpty()) buckets else listOfNotNull(
        fiveHourFallback?.let { UsageBucket(UsageBucket.KEY_FIVE_HOUR, it) },
        weekFallback?.let { UsageBucket(UsageBucket.KEY_SEVEN_DAY, it) },
    )

    CRCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Same two-letter tag and colour the session chips use, so the
                // row is recognisable as "the seat that session runs under".
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background((accentColor?.color ?: c.accent).copy(alpha = 0.20f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        account.initials,
                        style = CRType.pill,
                        color = accentColor?.color ?: c.accent,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        account.label, style = CRType.cardTitle, color = c.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (account.subtitle.isNotBlank()) {
                        Text(
                            account.subtitle, style = CRType.bodyDim, color = c.textDim,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (account.isDefault) {
                    Pill(text = "DEFAULT", background = c.tintAccent, foreground = c.accent)
                }
            }

            if (expiryDays != null && expiryDays <= ClaudeAccount.LOGIN_EXPIRY_WARN_DAYS) {
                val expired = expiryDays < 0
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        when {
                            expired -> "Přihlášení vypršelo"
                            expiryDays == 0 -> "Přihlášení vyprší dnes"
                            expiryDays == 1 -> "Přihlášení vyprší za 1 den"
                            expiryDays in 2..4 -> "Přihlášení vyprší za $expiryDays dny"
                            else -> "Přihlášení vyprší za $expiryDays dní"
                        },
                        style = CRType.bodyDim,
                        color = if (expired) c.disconnected else c.working,
                        modifier = Modifier.weight(1f),
                    )
                    if (onManageAccounts != null) {
                        TextButton(onClick = onManageAccounts) {
                            Text("Obnovit", style = CRType.pill, color = c.accent)
                        }
                    }
                }
            }

            if (shown.isEmpty()) {
                Text(
                    "Bez dat — účet se ještě nepodařilo dotázat.",
                    style = CRType.bodyDim, color = c.textDim,
                )
            } else {
                shown.forEach { bucket ->
                    UsageBucketBar(bucket)
                }
            }

            if (resets != null && resets.grants.isNotEmpty()) {
                LimitResetsRow(resets, onUseReset)
            }
        }
    }
}

/** "Resety limitů": how many full and Fable resets the login has left, until when, and the way to use one. */
@Composable
private fun LimitResetsRow(resets: com.clauderemote.model.LimitResets, onUseReset: ((com.clauderemote.model.LimitResets) -> Unit)?) {
    val c = CRTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Resety limitů", style = CRType.bodyDim, color = c.text)
            if (onUseReset != null && resets.grants.any { it.usableNow && it.resetsLeft > 0 }) {
                TextButton(onClick = { onUseReset(resets) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("Použít reset…", style = CRType.pill, color = c.accent)
                }
            }
        }
        for (full in listOf(true, false)) {
            val left = if (full) resets.fullLeft else resets.fableLeft
            val expiry = resets.firstExpiryMs(full)
            Text(
                (if (full) "Plný reset: " else "Fable reset: ") + left +
                    (if (left > 0 && expiry != null) " · do ${resetDate(expiry)}" else ""),
                style = CRType.bodyDim,
                color = if (left > 0) c.text else c.textDim,
            )
        }
    }
}

@Composable
private fun UsageBucketBar(bucket: UsageBucket) {
    val c = CRTheme.colors
    val pct = bucket.percent.coerceIn(0, 100)
    val barColor = when {
        pct < 50 -> c.ready
        pct < 80 -> c.working
        else -> c.disconnected
    }
    val shape = RoundedCornerShape(999.dp)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(bucket.label, style = CRType.bodyDim, color = c.text)
            Text(
                buildString {
                    append("$pct %")
                    // null reset = the payload didn't say; 0 = resets now. Only
                    // the former is silent.
                    bucket.resetMin?.let { append(" · reset za ${formatResetMinutes(it)}") }
                },
                style = CRType.bodyDim,
                color = c.textDim,
            )
        }
        Box(
            Modifier.fillMaxWidth().height(6.dp).clip(shape).background(c.surface2),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(pct / 100f)
                    .fillMaxHeight()
                    .background(barColor, shape),
            )
        }
    }
}

/** Local wall-clock `HH:mm` for the "refreshed at" line. */
private fun clockTime(epochMs: Long): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(epochMs))

/** "45 min", "2 h 15 min", "3 d 4 h" — short enough for the end of a bar caption. */
internal fun formatResetMinutes(min: Int): String {
    if (min <= 0) return "chvilku"
    val days = min / (60 * 24)
    val hours = (min % (60 * 24)) / 60
    val mins = min % 60
    return when {
        days > 0 -> if (hours > 0) "$days d $hours h" else "$days d"
        hours > 0 -> if (mins > 0) "$hours h $mins min" else "$hours h"
        else -> "$mins min"
    }
}
