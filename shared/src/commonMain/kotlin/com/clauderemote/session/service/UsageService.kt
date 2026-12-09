package com.clauderemote.session.service

import com.clauderemote.model.ClaudeAccount
import com.clauderemote.session.awaitForeground
import com.clauderemote.model.UsageBucket
import com.clauderemote.model.claudeConfigDirFor
import com.clauderemote.session.CostCalculator
import com.clauderemote.session.TabManager
import com.clauderemote.util.FileLogger
import com.clauderemote.util.isoToEpochMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val TAG = "SessionOrchestrator"

/**
 * How long a fetched usage payload stays good in the SERVER-SIDE cache
 * (see rateLimitCmd).
 *
 * The endpoint's quota is per ACCOUNT, and every client polled every
 * account independently — phone plus two desktops is 3 requests per
 * account per minute against a quota that answers roughly one. Measured
 * on the live box: the default seat's poll succeeded 2827 times on one
 * desktop and NOT ONCE on the phone (0 successes, 17× HTTP 429), which
 * is why the all-accounts page showed it as "no data". The desktop that
 * polls constantly simply wins every race.
 *
 * With the cache the endpoint sees ~one request per account per TTL no
 * matter how many devices are open, and every client reads the same
 * numbers. 90s rather than 60: the 5h window moves slowly, and it leaves
 * room for pollers whose phases nearly align.
 */
private const val USAGE_CACHE_TTL_SEC = 90

// Reads the OAuth access token from the credentials file ON THE SERVER and
// queries Anthropic's usage endpoint directly (free — usage metadata only, no
// model tokens, no subscription credit pool). OMC-independent: only needs the
// credentials file Claude Code keeps refreshed. SECURITY: the token is piped to
// curl via a stdin config file (`-K -`) so it never appears in argv/`ps`, and
// it never leaves the server — the app only ever receives the usage JSON.
//
// PER ACCOUNT: the credentials path is passed in, NOT taken from the server
// shell's environment. This exec runs in a plain SSH shell where
// CLAUDE_CONFIG_DIR is never set, so the old `${CLAUDE_CONFIG_DIR:-$HOME/.claude}`
// always resolved to the DEFAULT account — every session's chips showed the
// default seat's numbers no matter which login it was actually running under.
// [accountConfigDir] is `~/.claude` for the default account and
// `~/.claude-remote/accounts/<slug>` otherwise; it is shell-quoted by the caller.
internal fun rateLimitCmd(accountConfigDir: String): String =
    "CRED=\"$accountConfigDir/.credentials.json\"; " +
        "CD=\"\$HOME/.claude-remote/usage\"; mkdir -p \"\$CD\" 2>/dev/null; " +
        // One cache file per ACCOUNT, named after its config dir's basename
        // (`.claude` for the default login, the slug otherwise) reduced to the
        // filename charset so a slug can never escape the directory.
        // `tr -dc`, not `tr -c … '_'`: the translating form rewrites the trailing
        // NEWLINE too, so the file came out as `.claude_.json`. Deleting the
        // out-of-set bytes leaves `.claude` and a slug (already restricted to
        // this charset by accountSlugFromEmail) untouched.
        "CN=\$(basename \"$accountConfigDir\" | tr -dc 'A-Za-z0-9._@-'); " +
        "[ -n \"\$CN\" ] || CN=default; " +
        "CF=\"\$CD/\$CN.json\"; NOW=\$(date +%s); " +
        // Line 1 is the fetch time, the rest is the payload — `stat` differs
        // between GNU and BSD, this needs nothing but head/tail.
        "CT=\$(head -1 \"\$CF\" 2>/dev/null); " +
        "case \"\$CT\" in ''|*[!0-9]*) CT=0;; esac; " +
        "[ \$((NOW - CT)) -lt $USAGE_CACHE_TTL_SEC ] && { tail -n +2 \"\$CF\"; exit 0; }; " +
        // Scope the read to the claudeAiOauth OBJECT. `.credentials.json` also
        // holds an `mcpOAuth` section — one entry per MCP plugin the user has
        // authorised — and those entries carry their own `accessToken`, listed
        // BEFORE claudeAiOauth. A plain "first accessToken in the file" grep
        // therefore started sending a PLUGIN's token (a Vercel `vca_…`) to
        // api.anthropic.com the moment such a plugin was authorised: the
        // endpoint answered 429, the poller read that as a rate limit and
        // backed off politely, and the account showed "no data" forever while
        // looking exactly like quota contention.
        //
        // `tr -d` flattens the file first so this holds whether the JSON is
        // compact or pretty-printed; the greedy `.*` then drops everything up
        // to the claudeAiOauth object's opening brace.
        "T=\$(tr -d '\\n' < \"\$CRED\" 2>/dev/null | sed 's/.*\"claudeAiOauth\"[^{]*{//' | " +
        // Whitespace-tolerant: Claude Code writes this file compact today, but a
        // pretty-printed `"accessToken": "sk-…"` would slip through a pattern
        // that hardcodes `":"` and hand curl an empty Bearer.
        "grep -oE '\"accessToken\"[[:space:]]*:[[:space:]]*\"[^\"]+\"' | head -1 | " +
        "sed 's/.*:[[:space:]]*\"//; s/\"\$//'); " +
        // Never send a credential we cannot identify as the Claude one. If the
        // token format ever changes the chips go blank — visible and harmless —
        // instead of quietly shipping somebody else's secret to a third party.
        "case \"\$T\" in sk-ant-*) ;; *) echo '{}'; exit 0;; esac; " +
        // Serialise the miss: without the lock every client that finds the cache
        // stale fetches at once, which is the stampede this whole cache exists
        // to stop. The second check inside the lock catches the ones that were
        // queued behind the winner.
        "( flock -x 9 2>/dev/null; " +
        "CT=\$(head -1 \"\$CF\" 2>/dev/null); case \"\$CT\" in ''|*[!0-9]*) CT=0;; esac; " +
        "[ \$((\$(date +%s) - CT)) -lt $USAGE_CACHE_TTL_SEC ] && { tail -n +2 \"\$CF\"; exit 0; }; " +
        // The limit resets (`cedar_ember`) are served only to Claude Code's own surface: with curl's User-Agent the
        // block came back `eligible: false, ineligible_reason: "surface"` and no grants (2026-12-09). So the probe names
        // itself as the CLI does, with the newest Claude Code version installed on the box (it holds that login's token).
        "CV=\$(ls \"\$HOME/.local/share/claude/versions\" 2>/dev/null | grep -E '^[0-9]+\\.[0-9]+\\.[0-9]+\$' | sort -V | tail -1); " +
        "[ -n \"\$CV\" ] || CV=2.1.340; " +
        "OUT=\$(printf 'header = \"Authorization: Bearer %s\"\\nheader = \"anthropic-beta: oauth-2025-04-20\"\\nheader = \"User-Agent: claude-cli/%s (external, cli)\"\\nurl = \"https://api.anthropic.com/api/oauth/usage?cedar_ember=1\"\\n' \"\$T\" \"\$CV\" | " +
        // -w exposes the status: without it a 429 body is indistinguishable from
        // an empty reply, so the poller kept hammering a tripped rate limit.
        "curl -sK - --max-time 8 -w '\\nHTTP:%{http_code}' 2>/dev/null || echo '{}'); " +
        // Cache SUCCESSES only. Caching a 429 would hand the same failure to
        // every client for the whole TTL, and the retry is what recovers it.
        "case \"\$OUT\" in *'\"five_hour\"'*) " +
        "{ date +%s; printf '%s' \"\$OUT\"; } > \"\$CF.tmp.\$\$\" && mv \"\$CF.tmp.\$\$\" \"\$CF\";; " +
        "esac; " +
        "printf '%s' \"\$OUT\" " +
        ") 9>\"\$CF.lock\""

/**
 * 5h/week usage percents + reset minutes + usage tokens + per-server ccusage
 * polling. Extracted verbatim from SessionOrchestrator: the state, timing,
 * ordering, locking and atomic map operations are unchanged — a pure move so
 * the public API and runtime behavior stay identical.
 */
internal class UsageService(
    private val scope: CoroutineScope,
    private val registry: ConnectionRegistry,
    private val tabManager: TabManager,
    private val isBackground: () -> Boolean,
    private val onUsageUpdate: (Int?, Int?) -> Unit,
    /** [isBackground] as a flow: a backgrounded loop sleeps on it instead of waking every tick to skip it. */
    private val backgroundSignal: kotlinx.coroutines.flow.StateFlow<Boolean> = com.clauderemote.session.AppBackground.background,
) {
    // Last parsed usage tokens (for dashboard)
    private val _usageTokens = MutableStateFlow<CostCalculator.UsageTokens?>(null)
    val usageTokens: StateFlow<CostCalculator.UsageTokens?> = _usageTokens

    // Usage percentages keyed by USAGE KEY = [usageKey] (server id for the
    // default account, "serverId#slug" for any other login). 5h and weekly
    // limits are per LOGIN and shared by every session on it, so switching tabs
    // keeps the values put instead of resetting to '—' until the new tab fetches
    // them itself — while two sessions on two different seats no longer show
    // each other's numbers.
    private val _sessionUsagePercents = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val sessionUsagePercents: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _sessionUsagePercents
    private val _weekUsagePercents = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val weekUsagePercents: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _weekUsagePercents

    // Time-to-reset (minutes) parsed from the OMC `(XhYm)` suffix.
    private val _sessionResetMin = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val sessionResetMin: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _sessionResetMin
    private val _weekResetMin = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val weekResetMin: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _weekResetMin

    /**
     * EVERY rate-limit window the usage endpoint reported, keyed by [usageKey] —
     * the 5h and weekly pair the chips already show, plus the per-model caps
     * (Fable's weekly limit) that had nowhere to go before. Fed only by the
     * endpoint, never by the statusline scrape, so a bucket here is always a
     * first-party number.
     */
    private val _usageBuckets =
        kotlinx.coroutines.flow.MutableStateFlow<Map<String, List<UsageBucket>>>(emptyMap())
    val usageBuckets: kotlinx.coroutines.flow.StateFlow<Map<String, List<UsageBucket>>> = _usageBuckets

    /**
     * Each login's limit resets (full and Fable), keyed by [usageKey], from the same answer as [usageBuckets]: the
     * probe asks with `?cedar_ember=1` ([com.clauderemote.model.LimitResets]). An answer without the block (an older
     * client's cached answer, a login outside the experiment) keeps the last known value.
     */
    private val _limitResets =
        kotlinx.coroutines.flow.MutableStateFlow<Map<String, com.clauderemote.model.LimitResets>>(emptyMap())
    val limitResets: kotlinx.coroutines.flow.StateFlow<Map<String, com.clauderemote.model.LimitResets>> = _limitResets

    // Per-SERVER periodic polling jobs (keyed by server id). Usage (ccusage is
    // account-wide) and latency (all sessions share the physical link) are
    // identical for every session on a server — at 21 sessions on one box the
    // old per-session polls did 21× the SSH work to fetch one value.
    // ConcurrentHashMap + compute(): every session's attach/reconnect touches
    // its server's entry, overlapping with disconnects during a reconnect storm.
    private val usagePollingJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    // SEPARATE jobs map for the rate-limit chip poller. Kept apart from
    // usagePollingJobs so the two loops (ccusage token totals vs. the 5h/week
    // chips) are fully independent — different cadence, different source, and one
    // failing/cancelling never touches the other.
    //
    // Keyed per (server, ACCOUNT): the 5h/week limits belong to the login, so N
    // accounts on one server need N independent pollers. A data-class key (not a
    // concatenated string) so [stopPolling] can match a server exactly instead of
    // prefix-matching its id — the same prefix-match trap the tmux targets hit.
    private data class RateKey(val serverId: String, val accountSlug: String?)
    private val rateLimitPollingJobs = java.util.concurrent.ConcurrentHashMap<RateKey, kotlinx.coroutines.Job>()

    fun startServerUsagePolling(serverId: String) {
        // Idempotent: ccusage data is account-wide, one loop per server serves
        // every session on it. Don't restart on reattach — the loop resolves a
        // live connection fresh each tick, so it self-heals across reconnects.
        // compute() makes check-and-launch atomic per key against a concurrent
        // last-session teardown's remove()+cancel().
        usagePollingJobs.compute(serverId) { _, existing ->
            if (existing?.isActive == true) return@compute existing
            scope.launch {
                kotlinx.coroutines.delay(5000) // initial delay
                while (isActive) {
                    // Skip poll when app is in background — user can't see usage bar anyway.
                    // A missing connection (mid-reconnect) just skips this round —
                    // the old `?: break` exited the loop PERMANENTLY the first time
                    // a reconnect briefly emptied the connections map, leaving the
                    // chips dead until app restart.
                    if (!isBackground()) {
                        try {
                            // 60s budget: the first run may npm-install ccusage.
                            val output = registry.execRead(
                                serverId,
                                "which ccusage >/dev/null 2>&1 || npm install -g ccusage >/dev/null 2>&1; ccusage blocks --active --json --offline --no-color 2>/dev/null || echo '{}'",
                                totalMs = 60_000,
                                kind = ExecKind.SHORT,
                                periodic = true,
                            )
                            if (output != null) parseUsageJson(output)
                        } catch (_: Exception) {}
                    } else {
                        // Asleep until the app is back, then a poll within 0-3 s (not a wake every 2 min to skip it).
                        backgroundSignal.awaitForeground(120_000, com.clauderemote.session.RETURN_JITTER_MS)
                        continue
                    }
                    kotlinx.coroutines.delay(120_000) // poll every 2 min (was 30s)
                }
            }
        }
    }

    /**
     * Poll Anthropic's usage endpoint DIRECTLY so the 5h/week chips update
     * INDEPENDENTLY of interactive session activity and of OMC. Runs a small
     * shell command on the server (see [rateLimitCmd]) over the EXISTING shared
     * connection — free (usage metadata only, no `claude`/SDK/model tokens).
     *
     * One loop per (server, [accountSlug]) pair — the limits belong to the LOGIN,
     * so a second account on the same server polls its own credentials and
     * publishes under its own [usageKey]. null slug = the default `~/.claude`
     * login, whose key is the bare server id (so existing UI lookups by server id
     * keep working unchanged).
     *
     * Idempotent + self-healing exactly like startServerUsagePolling: compute()
     * makes check-and-launch atomic against a concurrent teardown's
     * remove()+cancel(), and a missing live session (mid-reconnect) skips the tick
     * rather than breaking the loop.
     */
    /** Whether the rate-limit poller of [accountSlug] on [serverId] runs (tests: F5f B6 starts the target's). */
    internal fun isRateLimitPolling(serverId: String, accountSlug: String?): Boolean =
        rateLimitPollingJobs[RateKey(serverId, accountSlug)]?.isActive == true

    fun startServerRateLimitPolling(serverId: String, accountSlug: String? = null) {
        val cmd = rateLimitCmd(serverConfigDir(accountSlug))
        val key = usageKey(serverId, accountSlug)
        rateLimitPollingJobs.compute(RateKey(serverId, accountSlug)) { _, existing ->
            if (existing?.isActive == true) return@compute existing
            scope.launch {
                kotlinx.coroutines.delay(2000) // small initial delay
                var backoffMs = 0L
                while (isActive) {
                    // Skip when backgrounded — user can't see the chips anyway.
                    if (!isBackground()) {
                        try {
                            // Any live connection to the server will do — the
                            // command names the account's credentials path
                            // explicitly, so it does not matter which session's
                            // transport carries it.
                            val output = registry.execRead(serverId, cmd, totalMs = 10_000, periodic = true)
                            if (output != null) {
                                if (isRateLimited(output)) {
                                    // Back off instead of retrying into the wall.
                                    // This endpoint's quota is per ACCOUNT and is
                                    // shared with whatever else uses that login —
                                    // notably the OMC statusline, which renders
                                    // "[API 429]" and loses its usage bars when we
                                    // monopolise it. Retrying on the fixed interval
                                    // kept the limit permanently tripped.
                                    backoffMs = if (backoffMs == 0L) RATE_LIMIT_BACKOFF_MS
                                    else (backoffMs * 2).coerceAtMost(RATE_LIMIT_BACKOFF_MAX_MS)
                                    FileLogger.log(
                                        TAG,
                                        "usage endpoint 429 for $key — backing off ${backoffMs / 1000}s",
                                    )
                                } else {
                                    backoffMs = 0L
                                    parseRateLimitJson(key, output)
                                }
                            }
                        } catch (_: Exception) {}
                    } else {
                        // Asleep until the app is back, then a poll within 0-3 s: a 429 backoff already ran out in the
                        // delay below, before this check.
                        backgroundSignal.awaitForeground(if (backoffMs > 0L) backoffMs else RATE_LIMIT_POLL_MS, com.clauderemote.session.RETURN_JITTER_MS)
                        continue
                    }
                    kotlinx.coroutines.delay(if (backoffMs > 0L) backoffMs else RATE_LIMIT_POLL_MS)
                }
            }
        }
    }

    /**
     * Parse Anthropic's usage-endpoint JSON via regex (no serialization dep,
     * same approach as parseUsageJson) and feed the chips through applyStatusline.
     * The `five_hour`/`seven_day` objects each carry a `utilization` percent and
     * an ISO `resets_at` (with a `+00:00` offset). Reset timestamps become
     * minutes-from-now. Only keys that parse are included; a blank/`{}`/unparseable
     * response is skipped (keeps the last value) — no OMC-cache fallback.
     */
    /**
     * True when the probe came back rate-limited. Checked before parsing so a 429
     * body (which carries no `five_hour`) isn't mistaken for "no data yet".
     */
    private fun isRateLimited(output: String): Boolean =
        Regex("HTTP:(\\d{3})").find(output)?.groupValues?.get(1) == "429"

    private fun parseRateLimitJson(key: String, json: String) {
        try {
            if (json.isBlank() || json.trim() == "{}") return

            val buckets = parseUsageBuckets(json, System.currentTimeMillis())
            if (buckets.isNotEmpty()) _usageBuckets.update { it + (key to buckets) }
            com.clauderemote.model.LimitResets.parse(json)?.let { r -> _limitResets.update { it + (key to r) } }

            // The chips' two windows come out of the SAME parse — a second pair
            // of regexes over the same payload could only ever drift from it.
            val fiveHourBucket = buckets.firstOrNull { it.key == UsageBucket.KEY_FIVE_HOUR }
            val weeklyBucket = buckets.firstOrNull { it.key == UsageBucket.KEY_SEVEN_DAY }
            val fiveHour = fiveHourBucket?.percent
            val weekly = weeklyBucket?.percent

            val update = mutableMapOf<String, Int>()
            fiveHour?.let { update["session"] = it }
            weekly?.let { update["week"] = it }
            fiveHourBucket?.resetMin?.let { update["session_reset_min"] = it }
            weeklyBucket?.resetMin?.let { update["week_reset_min"] = it }

            if (update.isEmpty()) return
            applyStatusline(key, update)
            // Log the model caps by their RAW key: the payload's naming is the
            // one thing this parser can't pin down from here, and the log is
            // what tells us when a bucket gets renamed.
            val extra = _usageBuckets.value[key].orEmpty().filter { it.isModelCap }
                .joinToString(" ") { "${it.key}=${it.percent}%" }
            FileLogger.log(TAG, "RateLimit[$key]: 5h=${fiveHour}% wk=${weekly}%${if (extra.isBlank()) "" else " $extra"}")
        } catch (e: Exception) {
            FileLogger.error(TAG, "RateLimit parse failed: ${e.message}", e)
        }
    }

    /**
     * Apply the 5h/week usage + reset-minute values scraped from the OMC
     * statusline. Keyed by [usageKey] (server + account), not by session —
     * switching to another session on the same server AND account then keeps the
     * values instead of resetting to "—" until that session happens to fetch them
     * itself, while a session on a different login gets its own numbers.
     */
    fun applyStatusline(usageKey: String, usage: Map<String, Int>) {
        usage["session"]?.let { s ->
            _sessionUsagePercents.update { it + (usageKey to s) }
        }
        usage["week"]?.let { w ->
            _weekUsagePercents.update { it + (usageKey to w) }
        }
        usage["session_reset_min"]?.let { m ->
            _sessionResetMin.update { it + (usageKey to m) }
        }
        usage["week_reset_min"]?.let { m ->
            _weekResetMin.update { it + (usageKey to m) }
        }
        onUsageUpdate(usage["session"], usage["week"])
    }

    /**
     * Cancel + drop this server's usage + rate-limit polling jobs (last session
     * left). ALL of the server's per-account rate-limit loops go, matched on the
     * key's serverId field — no string prefix matching, so a server whose id is a
     * prefix of another's is never caught in the sweep.
     */
    /**
     * Fetch one login's rate limits ONCE and publish them, for a screen that
     * wants numbers for accounts nothing is currently polling.
     *
     * Deliberately not a poll loop: this endpoint's quota belongs to the ACCOUNT
     * and is shared with the OMC statusline, so putting every listed login on a
     * 60s timer would trip 429s for the logins the user is actually working
     * under (see the backoff in [startServerRateLimitPolling]). The all-accounts
     * page therefore fetches on open and on an explicit refresh, and otherwise
     * renders whatever the running pollers publish.
     *
     * @return false when there was no live connection, the probe timed out, or
     *   the endpoint answered 429 — the caller shows the last known numbers.
     */
    suspend fun fetchRateLimitsOnce(serverId: String, accountSlug: String?): Boolean {
        return try {
            val output = registry.execRead(serverId, rateLimitCmd(serverConfigDir(accountSlug)), totalMs = 10_000)
                ?: return false
            if (isRateLimited(output)) {
                FileLogger.log(TAG, "one-shot usage fetch 429 for ${usageKey(serverId, accountSlug)}")
                false
            } else {
                parseRateLimitJson(usageKey(serverId, accountSlug), output)
                true
            }
        } catch (e: Exception) {
            FileLogger.log(TAG, "one-shot usage fetch failed: ${e.message}")
            false
        }
    }

    fun stopPolling(serverId: String) {
        usagePollingJobs.remove(serverId)?.cancel()
        rateLimitPollingJobs.keys.filter { it.serverId == serverId }.forEach { key ->
            rateLimitPollingJobs.remove(key)?.cancel()
        }
    }

    companion object {
        /**
         * State-map key for one LOGIN on one server. The default account keeps the
         * bare server id, so every existing lookup (`map[activeServerId]`) behaves
         * exactly as before multi-account; other logins get `serverId#slug`.
         */
        /**
         * Base cadence for the usage-endpoint poll, per ACCOUNT. Deliberately
         * slower than the old 30s: that was tuned when a single account polled,
         * and N accounts multiply the load on a quota that is also feeding the
         * OMC statusline for the same login.
         */
        private const val RATE_LIMIT_POLL_MS = 60_000L
        private const val RATE_LIMIT_BACKOFF_MS = 120_000L
        private const val RATE_LIMIT_BACKOFF_MAX_MS = 600_000L

        // Leading `-` is captured so a nonsensical negative clamps to 0 instead
        // of matching the digits after the sign and reading as +3%.
        private val BUCKET_UTIL_REGEX = Regex("\"utilization\"\\s*:\\s*(-?[\\d.]+)")
        private val BUCKET_RESET_REGEX = Regex("\"resets_at\"\\s*:\\s*\"([^\"]+)\"")

        /**
         * Every `{utilization, resets_at}` window in a usage payload, ordered for
         * display. Key-agnostic (see [UsageBucket]): a bucket the endpoint adds or
         * renames shows up without a code change, which is the point — the
         * premium-model cap's key has already moved once with the model lineup.
         *
         * `[^{}]*` bounds each match to an INNERMOST object, so an enclosing
         * wrapper object can't swallow its siblings into one bogus bucket, and an
         * object with no `utilization` (e.g. an `error` body) is dropped rather
         * than reported as 0%.
         */
        internal fun parseUsageBuckets(json: String, nowMs: Long): List<UsageBucket> =
            UsageBucket.order(
                Regex("\"([a-z0-9_]+)\"\\s*:\\s*\\{([^{}]*)\\}")
                    .findAll(json)
                    .mapNotNull { m ->
                        val body = m.groupValues[2]
                        val pct = BUCKET_UTIL_REGEX.find(body)?.groupValues?.get(1)
                            ?.toDoubleOrNull()?.roundToInt()?.coerceIn(0, 100)
                            ?: return@mapNotNull null
                        val resetMin = BUCKET_RESET_REGEX.find(body)?.groupValues?.get(1)
                            ?.let { iso -> isoToEpochMillis(iso) }
                            ?.let { ms -> ((ms - nowMs) / 60000).toInt().coerceAtLeast(0) }
                        UsageBucket(key = m.groupValues[1], percent = pct, resetMin = resetMin)
                    }
                    .toList()
            )

        fun usageKey(serverId: String, accountSlug: String?): String =
            if (accountSlug.isNullOrBlank() || accountSlug == ClaudeAccount.DEFAULT_SLUG) serverId
            else "$serverId#$accountSlug"

        /**
         * The account's config dir as a path the SERVER shell can expand inside a
         * double-quoted string — so `~` becomes `$HOME` (a literal `~` there does
         * NOT expand). Default account ⇒ `$HOME/.claude`, which is what this probe
         * has always read.
         *
         * The slug is reduced to the filesystem-name charset first: it is
         * interpolated into a double-quoted shell string, and a malformed slug must
         * not be able to break out of the quotes. A slug that doesn't survive that
         * can't name a real account dir anyway, so it falls back to the default
         * (the probe then simply finds no credentials and the tick no-ops).
         */
        internal fun serverConfigDir(accountSlug: String?): String {
            val home = "\$HOME"
            if (claudeConfigDirFor(accountSlug) == null) return "$home/.claude"
            val safe = accountSlug!!.filter { it.isLetterOrDigit() || it in "._-@" }
            if (safe.isEmpty() || safe == "." || safe == "..") return "$home/.claude"
            return "$home/${ClaudeAccount.ACCOUNTS_ROOT.removePrefix("~/")}/$safe"
        }
    }

    private fun parseUsageJson(json: String) {
        try {
            if (json.isBlank() || json.trim() == "{}") return
            // Parse token counts from ccusage blocks JSON
            // Sum all token types for real usage
            val inputTokens = Regex("\"inputTokens\"\\s*:\\s*(\\d+)").find(json)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val outputTokens = Regex("\"outputTokens\"\\s*:\\s*(\\d+)").find(json)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val cacheCreation = Regex("\"cacheCreationInputTokens\"\\s*:\\s*(\\d+)").find(json)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val cacheRead = Regex("\"cacheReadInputTokens\"\\s*:\\s*(\\d+)").find(json)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L

            val totalUsed = inputTokens + outputTokens + cacheCreation + cacheRead
            if (totalUsed == 0L) return

            // Store for dashboard
            _usageTokens.value = CostCalculator.UsageTokens(
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cacheCreationTokens = cacheCreation,
                cacheReadTokens = cacheRead
            )

            // Parse remaining minutes from projection
            val remaining = Regex("\"remainingMinutes\"\\s*:\\s*(\\d+)").find(json)
                ?.groupValues?.get(1)?.toIntOrNull()

            // Estimate percentage: remaining/300min (5h) = remaining fraction
            val pct = if (remaining != null && remaining < 300) {
                ((1.0 - remaining.toDouble() / 300.0) * 100).toInt().coerceIn(0, 100)
            } else {
                // Fallback: burn rate based
                val burnRate = Regex("\"tokensPerMinute\"\\s*:\\s*([\\d.]+)").find(json)
                    ?.groupValues?.get(1)?.toDoubleOrNull() ?: return
                if (burnRate <= 0) return
                val estimatedTotal = burnRate * 300 // 5h in minutes
                ((totalUsed.toDouble() / estimatedTotal) * 100).toInt().coerceIn(0, 100)
            }
            FileLogger.log(TAG, "Usage: ${totalUsed} tokens, ${remaining}min remaining, ${pct}%")
            onUsageUpdate(pct, null)
        } catch (e: Exception) {
            FileLogger.error(TAG, "Usage parse failed: ${e.message}", e)
        }
    }
}
