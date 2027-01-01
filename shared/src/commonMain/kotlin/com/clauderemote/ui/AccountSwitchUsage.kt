package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.UsageBucket
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** Where the switch dialog gets the limits of a login (slug, null = the default one) of the session's server. */
class AccountUsageSource(
    val serverId: String,
    /** The last known limits; empty = none. */
    val of: (slug: String?) -> List<UsageBucket>,
    /** One read from the server; false = no fresh numbers. */
    val refresh: suspend (slug: String?) -> Boolean,
)

/** What the usage endpoint said, else the two windows the chips know. */
internal fun knownUsage(buckets: List<UsageBucket>?, fiveHour: Int?, week: Int?): List<UsageBucket> =
    if (!buckets.isNullOrEmpty()) buckets else listOfNotNull(
        fiveHour?.let { UsageBucket(UsageBucket.KEY_FIVE_HOUR, it) },
        week?.let { UsageBucket(UsageBucket.KEY_SEVEN_DAY, it) },
    )

/**
 * Reads every login once while the dialog is open, one after another (the endpoint's quota and the server's channels are
 * shared, no polling). The result: slug → did fresh numbers come; no entry = not answered yet.
 */
@Composable
internal fun rememberUsageReads(accounts: List<ClaudeAccount>, source: AccountUsageSource?): Map<String?, Boolean> {
    val serverId = source?.serverId
    val reads = remember(serverId) { mutableStateMapOf<String?, Boolean>() }
    val latest by rememberUpdatedState(source)
    val slugs = accounts.map { if (it.isDefault) null else it.slug }
    LaunchedEffect(slugs, serverId) {
        for (slug in slugs) if (slug !in reads) reads[slug] = (latest ?: return@LaunchedEffect).refresh(slug)
    }
    return reads
}

/**
 * One login's limits in the switch dialog, two to a line. [fresh]: null = still reading, false = the read failed. The two
 * usual windows have their place from the start, so an answer does not move the logins under the finger.
 */
@Composable
internal fun AccountSwitchUsage(buckets: List<UsageBucket>, fresh: Boolean?) {
    val shown: List<Pair<String, UsageBucket?>> =
        if (buckets.isEmpty()) listOf("5h" to null, "Week" to null) else UsageBucket.order(buckets).map { it.label to it }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        shown.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { (label, b) -> Limit(label, b, Modifier.weight(1f), fresh) }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Limit(label: String, b: UsageBucket?, modifier: Modifier, fresh: Boolean?) {
    val c = CRTheme.colors
    val pct = b?.percent?.coerceIn(0, 100)
    val shape = RoundedCornerShape(999.dp)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(if (pct == null) "$label –" else "$label $pct %", style = CRType.bodyDim, color = if (pct == null) c.textDim else if (pct >= 100) c.disconnected else c.text)
        Box(Modifier.fillMaxWidth().height(4.dp).clip(shape).background(c.surface2)) {
            if (pct != null) Box(Modifier.fillMaxWidth(pct / 100f).fillMaxHeight().background(usageColor(pct), shape))
        }
        val reset = b?.resetMin
        val line = when {
            fresh == null -> if (b == null) "loading…" else "refreshing…"
            b == null -> "not available"
            // minutes to the reset were counted at that older read: now they would be wrong
            !fresh -> "older number"
            reset == null -> ""
            else -> if (reset <= 0) "reset now" else "reset ${formatResetMinutes(reset)}"
        }
        Text(line, style = CRType.bodyDim, color = c.textDim)
    }
}
