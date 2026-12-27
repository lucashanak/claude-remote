package com.clauderemote.session.service

import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.FolderPolicy
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.storage.KeyValueStore
import com.clauderemote.util.FileLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * Jarvis F5f, kontrakt A (`f5f/01-dodatek-po-kritice.md`): Jarvis moves ANOTHER running session to another account
 * by asking the app — the F5d contract ([JarvisSwitch]) generalised to any session and any device that holds its tab.
 *
 * A1 `~/.claude-remote/jarvis/session-switch/` (700, files 600, tmp + rename) holds one request per file `<id>.json`,
 *    id `sw-<UTC YYYYMMDDTHHMMSS>-<4hex>`: `{"v":1,"id","at","expires","tmux","claudeSessionId","from","to","why","ops"}`.
 * A2 The claim is one shell on the server: `now < expires` (the server's clock) and the action (`ops`, else the request
 *    id) is in `ops/ledger.jsonl` as approved or started, then `mv <id>.json <id>.taken`; whoever's `mv` fails does
 *    nothing. The result is `<id>.result.json` `{"id","tmux","to","by","at","ok","error"}`.
 * A3 Busy is no result: busy and every local refusal before the respawn put the request back (`mv -n <id>.taken
 *    <id>.json`, only while it has not expired) and write NO result; this device tries it again no sooner than in 60 s.
 *    Final are only `ok:true`, `ok:false` (mismatch, nologin, notallowed, a failed respawn) and `ok:null` (the run's
 *    end not seen).
 * A4 `ok:true` results stay 24 h on the server: every device reads them to align its tab (B7).
 * The claim is in two steps (dodatek po ověření): the switch itself moves `<id>.taken` to `<id>.running` right before
 *    the respawn, in the same shell; `.taken` already gone (jarvis-d decided the request) = nothing runs, no result.
 *
 * The client never writes a request, never deletes one and never touches the F5d files (`switch-request.json`).
 */
data class SessionSwitchRequest(
    val id: String,
    /** Server ms. */
    val at: Long,
    /** Server ms; never claimed at or after it. */
    val expires: Long,
    val tmux: String,
    val claudeSessionId: String?,
    val from: String?,
    /** A slug of `~/.claude-remote/accounts/` or `default`. */
    val to: String,
    val why: String?,
    /** The action's id in `ops/ledger.jsonl` (`x-…`), null for an action Jarvis ran at once (then the request's id). */
    val ops: String?,
)

/** An `ok:true` result as every device reads it (A4): this session now runs on [to]. */
data class SessionSwitchDone(val id: String, val tmux: String, val to: String)

/**
 * What a device knows of one of its tabs for the switch: identity, the model the launch builder needs, and the facts
 * of dodatek B2 that make it refuse before any claim.
 */
data class SessionSwitchTab(
    val sessionId: String,
    val serverId: String,
    val tmux: String,
    /** Null = the default login. */
    val accountSlug: String?,
    val claudeSessionId: String?,
    val folder: String,
    val mode: ClaudeMode,
    val model: ClaudeModel,
    /** The server's home for the folder policy ([com.clauderemote.model.policyHomeFor]); null = unknown. */
    val home: String? = null,
    /** Jarvis' own tab (`jarvis/self`, his fixed name): F5d moves him, never this. */
    val jarvis: Boolean = false,
    /** The user switched this tab's account in the UI and the process has not been seen on it yet. */
    val userSwitchPending: Boolean = false,
    /** In the undo window of a close. */
    val closing: Boolean = false,
    /** A rename of unknown outcome is not settled yet. */
    val renameUncertain: Boolean = false,
)

object SessionSwitch {
    const val DIR = "~/.claude-remote/jarvis/session-switch"
    private const val DIR_SH = "\"\$HOME/.claude-remote/jarvis/session-switch\""

    /** `sw-<UTC YYYYMMDDTHHMMSS>-<4hex>` — never one of F5d's `s-`, a wake's `w-`, a proposal's `x-`, mail `m-`, `t-`. */
    val ID = Regex("^sw-\\d{8}T\\d{6}-[0-9a-f]{4}$")
    private val OPS = Regex("^[a-z]{1,4}-[A-Za-z0-9-]{1,80}$")
    /** A claude conversation id is a lowercase UUID; nothing else (a leading `-` read as a flag) addresses one (A13). */
    private val SESSION_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }

    /** I7, the same rule as `jarvismail.HIGH_IMPACT`: a PROD/DB-/deploy/Proxmox session is never moved. */
    private val HIGH_IMPACT = Regex("prod(?!ej|ukt(?!i[ov]))|db-|deploy|proxmox", RegexOption.IGNORE_CASE)

    fun highImpact(tmux: String): Boolean = HIGH_IMPACT.containsMatchIn(tmux)

    /** At most this many switches carried out (ok or unknown) per device and UTC day (dodatek B3). */
    const val DAILY_MAX = 20

    /** A request given back is not claimed again by the same device for this long (A3). */
    const val RETRY_MS = 60_000L

    /** The poll's output is cut at this many bytes (B1); a file cut by it is not parsed. */
    const val POLL_MAX_BYTES = 16_384

    private const val NOW = "__cr_now__"
    private const val REQ = "__cr_swreq__"
    private const val RES = "__cr_swres__"
    private const val END = "__cr_swend__"

    /**
     * B1, one exec per server and tick: the server's clock in ms, then every request (`sw-*.json`, not the results) and
     * every result younger than 24 h, each behind its marker, the whole cut at [POLL_MAX_BYTES]; the end marker says
     * the read finished. Requests come first, so a full directory of results never hides one.
     */
    val POLL: String = "printf '$NOW %s\\n' \"\$(date +%s%3N)\"; " +
        "if cd $DIR_SH 2>/dev/null; then { " +
        "for f in sw-*.json; do case \"\$f\" in *.result.json) continue;; esac; " +
        "[ -f \"\$f\" ] && { printf '\\n$REQ\\n'; head -c 4096 \"\$f\"; }; done; " +
        "find . -maxdepth 1 -type f -name 'sw-*.result.json' -mmin -1440 2>/dev/null | while IFS= read -r f; do " +
        "printf '\\n$RES\\n'; head -c 2048 \"\$f\"; done; } | head -c $POLL_MAX_BYTES; fi; printf '\\n$END\\n'"

    data class Poll(val serverNowMs: Long?, val requests: List<SessionSwitchRequest>, val done: List<SessionSwitchDone>)

    /** Null = the poll did not finish (no end marker): nothing is decided from half an answer. */
    fun parsePoll(out: String?): Poll? {
        val o = out ?: return null
        val n = o.indexOf(NOW)
        val e = o.lastIndexOf("\n$END")
        if (n < 0 || e < n) return null
        val now = o.substring(n + NOW.length).lineSequence().firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it > 1_000_000_000_000 }
        val body = o.substring(n, e)
        val requests = mutableListOf<SessionSwitchRequest>()
        val done = mutableListOf<SessionSwitchDone>()
        Regex("\n(${REQ}|${RES})\n").findAll(body).toList().let { marks ->
            marks.forEachIndexed { i, m ->
                val text = body.substring(m.range.last + 1, if (i + 1 < marks.size) marks[i + 1].range.first else body.length)
                if (m.groupValues[1] == REQ) parseRequest(text)?.let { requests += it } else parseDone(text)?.let { done += it }
            }
        }
        return Poll(now, requests.distinctBy { it.id }, done.distinctBy { it.id })
    }

    private fun obj(text: String?): JsonObject? {
        val t = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try { JSON.parseToJsonElement(t) as? JsonObject } catch (_: Exception) { null }
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    /** The value exactly as written (no trim): an id or a name that is not exactly one never addresses a file or a session. */
    private fun JsonObject.raw(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.toLong()

    /** A request file, or null when torn or not one this app may act on (version, id, name, slot, times, `ops`). */
    fun parseRequest(text: String?): SessionSwitchRequest? {
        val o = obj(text) ?: return null
        if (o.num("v") != 1L) return null
        val id = o.raw("id")?.takeIf { ID.matches(it) } ?: return null
        val tmux = o.raw("tmux")?.takeIf { TmuxNameParser.isPlausibleName(it) } ?: return null
        val to = o.raw("to")?.takeIf { JarvisAccountsFile.validSlot(it) } ?: return null
        val at = o.num("at") ?: return null
        val expires = o.num("expires")?.takeIf { it > at } ?: return null
        val ops = o.str("ops")
        if (ops != null && !OPS.matches(ops)) return null
        val sid = o.str("claudeSessionId")?.takeIf { SESSION_ID.matches(it) }
        return SessionSwitchRequest(id, at, expires, tmux, sid, o.str("from"), to, o.str("why")?.take(300), ops)
    }

    /** An `ok:true` result (A4); any other result, or a torn one, is not a fact to align with. */
    fun parseDone(text: String?): SessionSwitchDone? {
        val o = obj(text) ?: return null
        if ((o["ok"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } != true) return null
        val id = o.raw("id")?.takeIf { ID.matches(it) } ?: return null
        val tmux = o.raw("tmux")?.takeIf { TmuxNameParser.isPlausibleName(it) } ?: return null
        val to = o.raw("to")?.takeIf { JarvisAccountsFile.validSlot(it) } ?: return null
        return SessionSwitchDone(id, tmux, to)
    }

    /** The account slug a tab carries for [slot]: `default` is the `~/.claude` login, null in the model. */
    fun accountSlugOf(slot: String?): String? = slot?.takeUnless { it.isBlank() || it == ClaudeAccount.DEFAULT_SLUG }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** `"expires"` of file [f] (in the current dir), read by the shell itself: the server's own copy decides. */
    private fun expiresOf(f: String) =
        "E=\$(tr -d '\\n' < $f 2>/dev/null | grep -o '\"expires\"[[:space:]]*:[[:space:]]*[0-9]*' | head -n 1 | grep -o '[0-9]*\$'); N=\$(date +%s%3N)"

    sealed interface Claim {
        /**
         * This device took [request]; [policies] is `folder-policies.json` as read in the same shell ([NO_POLICIES] = no
         * file, null = there but unreadable or empty), [accounts] the account dirs of `~/.claude-remote/accounts/`
         * (null = not read).
         */
        data class Taken(val request: SessionSwitchRequest?, val policies: String?, val accounts: Set<String>? = null) : Claim
        data object Expired : Claim
        /** The action is not in the ledger as approved or started (A2): nobody runs it. */
        data object Unapproved : Claim
        /** Another device was faster (or the file is gone). */
        data object Lost : Claim
        /** No answer: nothing is known, nothing was taken by us as far as we can tell. */
        data object Unread : Claim
    }

    /**
     * A2 in one shell: the request's own `expires` against the server's clock, the action approved or started in the
     * ledger (`grep -F` of the quoted id, then its `ev`), and only then `mv`. The claimer sees the content it took and
     * `folder-policies.json` read in the same run (B3, no second exec, no "no answer" taken for "no policy").
     */
    fun claimCommand(req: SessionSwitchRequest): String {
        require(ID.matches(req.id))
        val key = req.ops ?: req.id
        require(OPS.matches(key) || ID.matches(key))
        val f = sq(req.id + ".json")
        val t = sq(req.id + ".taken")
        return "cd $DIR_SH 2>/dev/null && [ -f $f ] || { echo __cr_lost__; exit 0; }; ${expiresOf(f)}; " +
            "if [ -z \"\$E\" ] || [ \"\$N\" -ge \"\$E\" ]; then echo __cr_expired__; exit 0; fi; " +
            "if ! grep -F -- ${sq("\"$key\"")} ../ops/ledger.jsonl 2>/dev/null | grep -Eq '\"ev\"[[:space:]]*:[[:space:]]*\"(approved|started)\"'; " +
            "then echo __cr_unapproved__; exit 0; fi; " +
            "mv $f $t 2>/dev/null || { echo __cr_lost__; exit 0; }; " +
            "printf '__cr_claimed__\\n'; cat $t; printf '\\n__cr_pol__\\n'; " +
            // a missing file = no policy; one that is there but cannot be read = unreadable (A10, fail-closed)
            "PF=\"\$HOME/.claude-remote/folder-policies.json\"; if [ ! -e \"\$PF\" ]; then printf '__NONE__'; " +
            "else cat \"\$PF\" 2>/dev/null || printf '__UNREADABLE__'; fi; printf '\\n__cr_acc__\\n'; " +
            "for d in \"\$HOME\"/.claude-remote/accounts/*/; do [ -d \"\$d\" ] && basename \"\$d\"; done; printf '__cr_claimend__\\n'"
    }

    fun parseClaim(out: String?): Claim {
        val o = out ?: return Claim.Unread
        val c = o.indexOf("__cr_claimed__\n")
        if (c >= 0) {
            val p = o.indexOf("\n__cr_pol__\n", c)
            val a = o.indexOf("\n__cr_acc__\n", p + 1)
            val e = o.indexOf("__cr_claimend__", a + 1)
            // taken but the run's end not seen: the content is unknown, the caller gives it back
            if (p < 0 || a < 0 || e < 0) return Claim.Taken(null, null)
            val pol = when (val raw = o.substring(p + "\n__cr_pol__\n".length, a).trim()) {
                "__NONE__" -> NO_POLICIES
                // an empty file or one that could not be read is no answer, never "no policy" (A10)
                "", "__UNREADABLE__" -> null
                else -> raw
            }
            val accounts = o.substring(a + "\n__cr_acc__\n".length, e).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            return Claim.Taken(parseRequest(o.substring(c + "__cr_claimed__\n".length, p)), pol, accounts)
        }
        return when {
            "__cr_expired__" in o -> Claim.Expired
            "__cr_unapproved__" in o -> Claim.Unapproved
            "__cr_lost__" in o -> Claim.Lost
            else -> Claim.Unread
        }
    }

    /** [Claim.Taken.policies] when the server has no `folder-policies.json` (every account allowed). */
    const val NO_POLICIES = "{}"

    /**
     * A3: the request goes back (`mv -n`) only while it has not expired; an expired one stays `.taken` without a
     * result and jarvis-d decides it from the process (A3, 10 min after the claim). Prints `__cr_returned__` only when
     * the file is back.
     */
    fun returnCommand(id: String): String {
        require(ID.matches(id))
        val f = sq("$id.json")
        val t = sq("$id.taken")
        return "cd $DIR_SH 2>/dev/null || exit 0; ${expiresOf(t)}; " +
            "if [ -n \"\$E\" ] && [ \"\$N\" -lt \"\$E\" ]; then mv -n $t $f 2>/dev/null; " +
            "if [ -f $f ] && [ ! -e $t ]; then echo __cr_returned__; else echo __cr_kept__; fi; else echo __cr_kept__; fi"
    }

    /** A2's result, in the contract's key order, every key present (`error` null on success). */
    fun resultJson(req: SessionSwitchRequest, installId: String, atMs: Long, ok: Boolean?, error: String?): String {
        fun q(s: String) = JsonPrimitive(s).toString()
        val by = "app:" + installId.filter { it.isLetterOrDigit() || it in "-_." }.take(64)
        return "{\"id\":${q(req.id)},\"tmux\":${q(req.tmux)},\"to\":${q(req.to)},\"by\":${q(by)},\"at\":$atMs,\"ok\":$ok," +
            "\"error\":${error?.let { q(it.take(300)) } ?: "null"}}"
    }

    /**
     * Written as 600 (umask) and atomically (tmp + mv), as a short base64 argument; one line ending in a newline, the
     * file the server lane's golden fixture is byte for byte.
     */
    fun resultCommand(id: String, json: String): String {
        require(ID.matches(id))
        val b64 = java.util.Base64.getEncoder().encodeToString((json + "\n").encodeToByteArray())
        return "cd $DIR_SH 2>/dev/null && umask 077 && printf %s '$b64' | base64 -d > ${sq(".$id.result.tmp")} && " +
            "mv -f ${sq(".$id.result.tmp")} ${sq("$id.result.json")} && echo __cr_ok__"
    }

    // ── B3: the app's own bars (the second layer; the Python CLI is the first) ─────────────────────────────────────

    /**
     * Why this device refuses [req] for [tab] for good (`ok:false notallowed: …`), null = allowed. [policies] is the
     * server's `folder-policies.json` ([NO_POLICIES] = none); [accounts] the account dirs on the server. Fail-closed
     * (A10): a blob that is not wholly readable, or a folder rule whose allowed accounts none exists on the server
     * (`default` always does), ⇒ [POLICY_UNREADABLE] — given back, not final.
     */
    fun notAllowed(req: SessionSwitchRequest, tab: SessionSwitchTab, policies: String?, accounts: Set<String>?): String? {
        if (highImpact(req.tmux) || highImpact(tab.tmux)) return "notallowed: PROD/DB-/deploy/Proxmox session"
        if (tab.model.isLocal) return "notallowed: a local-model session has no account to move"
        val policy = policyFor(policies, tab) ?: return POLICY_UNREADABLE
        val allowed = policy.allowedAccountSlugs
        if (allowed.isNotEmpty() && allowed.none { it == ClaudeAccount.DEFAULT_SLUG || accounts.orEmpty().contains(it) }) return POLICY_UNREADABLE
        if (allowed.isNotEmpty() && req.to !in allowed) {
            return "notallowed: ${req.to} is outside the folder policy of ${tab.folder}"
        }
        return null
    }

    const val POLICY_UNREADABLE = "policy unreadable"

    /**
     * The folder's [FolderPolicy] through the app's own matching ([FolderPolicyStorage]); null = the blob is not wholly
     * readable (A10): not a JSON object, a value that is not an object, or a rule the app's own decoder refuses (that
     * decoder drops the whole blob, which would read as "no policy").
     */
    internal fun policyFor(policies: String?, tab: SessionSwitchTab): FolderPolicy? {
        val raw = policies ?: return null
        val o = obj(raw) ?: return null
        if (o.values.any { it !is JsonObject }) return null
        val store = FolderPolicyStorage(MemoryStore())
        store.importFromServer(tab.serverId, raw)
        if (store.forServer(tab.serverId).size != o.size) return null
        return store.get(tab.serverId, tab.folder, tab.home)
    }

    private class MemoryStore : KeyValueStore {
        private val m = HashMap<String, Any>()
        override fun getString(key: String, default: String) = m[key] as? String ?: default
        override fun putString(key: String, value: String) { m[key] = value }
        override fun putStringSync(key: String, value: String) { m[key] = value }
        override fun getInt(key: String, default: Int) = m[key] as? Int ?: default
        override fun putInt(key: String, value: Int) { m[key] = value }
        override fun getBoolean(key: String, default: Boolean) = m[key] as? Boolean ?: default
        override fun putBoolean(key: String, value: Boolean) { m[key] = value }
    }

    // ── B4 + B5: the check and the relaunch, one shell on the server ───────────────────────────────────────────────

    const val SWITCH_TOKEN = "CR_SSWITCH"

    /** The `case` patterns of the permission class (`yolo` or `pm:<--permission-mode>`) a live process of [mode] has. */
    internal fun modePatterns(mode: ClaudeMode): String = when (mode) {
        ClaudeMode.YOLO -> "yolo"
        ClaudeMode.NORMAL -> "'pm:'|'pm:default'"
        ClaudeMode.PLAN -> "'pm:'|'pm:default'|'pm:plan'"
        ClaudeMode.AUTO_ACCEPT -> "'pm:acceptEdits'"
        ClaudeMode.AUTO -> "'pm:auto'"
    }

    /**
     * The whole switch of [tab] to [to] as ONE shell run on the server (sent on stdin behind [StdinScript.EXEC]):
     * 1. [to]'s config dir has a login (`oauthAccount.emailAddress`), else `NOLOGIN` — no provisioning;
     * 2. ReplyGuard's [ServerExpectation.IdleOrLimited] check of the pane and its empty input box (B4);
     * 3. only after `CR_REPLY IDLE`, in the same shell: the session has exactly one pane (else `MISMATCH panes`, A4);
     *    claude's pid under it (as [com.clauderemote.session.ClaudeConfig.paneFolderProbe]), its cwd and from
     *    `/proc/<pid>/cmdline` (the first of each before `--`) its permission flags, `--model` and conversation
     *    (`--resume`/`--session-id`, also as `--x=v`). The tab's mode must give the same permission class
     *    (`--dangerously-skip-permissions` or `--permission-mode bypassPermissions` = yolo, else the `--permission-mode`
     *    value) and `--allow-dangerously-skip-permissions` exactly as the builder gives it for that mode (A7); a
     *    `--model` the process has must be the tab's; its conversation must be [claudeSessionId] (A3) — else
     *    `MISMATCH mode|flags|model|conversation`, nothing respawned: never NORMAL→YOLO nor the other way, never
     *    another conversation;
     * 4. the transcript must be where [to] loads it from (`<config dir>/projects/<any>/<uuid>.jsonl`, `~/.claude` for
     *    `default`), else `TRANSCRIPT` (A5): a switch never starts a new conversation (`--session-id`);
     * 5. the hook event read again right before the respawn: changed = `BUSY` (A12);
     * 6. the second claim (dodatek po ověření, kontrakt `.running`): `mv -n <id>.taken <id>.running`, and `.running` there
     *    with `.taken` gone — else `REVOKED`, nothing respawned: jarvis-d may have decided the request already (it deletes
     *    `.taken` after `expires` + its verify time and tells the user the session stayed), so a run that comes too late
     *    never moves it. Every check above stays before this `mv`; `.running` is jarvis-d's to delete with the result;
     * 7. `respawn-pane -k` of that pane and the launch line typed into it: `cd` into the process' cwd, then the app's
     *    own builder ([com.clauderemote.session.ClaudeConfig.buildLaunchCommand] with `--resume`) with the tab's mode and
     *    model, under [to]'s `CLAUDE_CONFIG_DIR` — for `default` with the variable unset (a tmux global environment must
     *    not hand it another login).
     */
    fun switchScript(tab: SessionSwitchTab, claudeSessionId: String, to: String, requestId: String): String {
        require(JarvisAccountsFile.validSlot(to))
        require(SESSION_ID.matches(claudeSessionId))
        require(ID.matches(requestId))
        val taken = "$DIR_SH/${sq("$requestId.taken")}"
        val running = "$DIR_SH/${sq("$requestId.running")}"
        val slug = accountSlugOf(to)
        // folder "." — the shell has already cd'd into claude's own cwd; always --resume (the transcript is checked)
        val launch = com.clauderemote.session.ClaudeConfig.buildLaunchCommand(".", tab.mode, tab.model, claudeSessionId, resume = true, accountSlug = slug)
        val tm = "timeout -k 1 2 tmux -u"
        val tok = SWITCH_TOKEN
        val cfg = if (slug == null) "\"\$HOME/.claude.json\"" else "\"\$HOME/.claude-remote/accounts/\"${sq(slug)}\"/.claude.json\""
        val projects = if (slug == null) "\"\$HOME\"/.claude/projects" else "\"\$HOME\"/.claude-remote/accounts/${sq(slug)}/projects"
        val unset = if (slug == null) "unset CLAUDE_CONFIG_DIR; " else ""
        // what the builder gives for the tab's mode: `--allow-dangerously-skip-permissions` for every mode but YOLO
        val allow = if ("--allow-dangerously-skip-permissions" in com.clauderemote.session.ClaudeConfig.modeArgs(tab.mode)) 1 else 0
        val type = "$tm send-keys -t \"\$P\" \"\$SWRUN\" Enter 2>/dev/null"
        val then = "SWNP=\$($tm list-panes -s -t ${sq("=" + tab.tmux + ":")} -F '#{pane_id}' 2>/dev/null | grep -c .); " +
            "SWPP=\$($tm display-message -p -t \"\$P\" '#{pane_pid}' 2>/dev/null); SWCP=; " +
            "if [ -n \"\$SWPP\" ]; then for q in \$SWPP \$(pgrep -P \"\$SWPP\" 2>/dev/null) " +
            "\$(for c in \$(pgrep -P \"\$SWPP\" 2>/dev/null); do pgrep -P \"\$c\" 2>/dev/null; done); do " +
            "if [ -z \"\$SWCP\" ] && [ \"\$(cat /proc/\$q/comm 2>/dev/null)\" = claude ]; then SWCP=\$q; fi; done; fi; " +
            "if [ \"\$SWNP\" -gt 1 ] 2>/dev/null; then echo '$tok MISMATCH panes'; " +
            "elif [ \"\$SWNP\" != 1 ]; then echo '$tok NOPANE'; " +
            "elif [ -z \"\$SWCP\" ]; then echo '$tok NOCLAUDE'; else " +
            "SWCWD=\$(readlink \"/proc/\$SWCP/cwd\" 2>/dev/null); " + ARGS_READ.replace("\$PID", "\$SWCP") +
            "if [ \"\$SWD\" = 1 ] || [ \"\$SWPM\" = bypassPermissions ]; then SWCLS=yolo; else SWCLS=\"pm:\$SWPM\"; fi; " +
            "case \"\$SWCLS\" in ${modePatterns(tab.mode)}) SWMOK=1;; *) SWMOK=0;; esac; " +
            "SWTR=0; for f in $projects/*/$claudeSessionId.jsonl; do [ -f \"\$f\" ] && SWTR=1; done; " +
            "if [ -z \"\$SWCWD\" ] || [ ! -d \"\$SWCWD\" ]; then echo '$tok NOCWD'; " +
            "elif [ \"\$SWMOK\" != 1 ]; then echo \"$tok MISMATCH mode \$SWCLS\"; " +
            "elif [ \"\$SWA\" != $allow ]; then echo '$tok MISMATCH flags'; " +
            "elif [ -n \"\$SWMO\" ] && [ \"\$SWMO\" != ${sq(tab.model.cliValue.orEmpty())} ]; then echo \"$tok MISMATCH model \$SWMO\"; " +
            "elif [ \"\$SWSID\" != ${sq(claudeSessionId)} ]; then echo '$tok MISMATCH conversation'; " +
            "elif [ \"\$SWTR\" != 1 ]; then echo '$tok TRANSCRIPT'; " +
            "else rd; if [ \"\$L\" != \"\$L0\" ]; then echo '$tok BUSY'; " +
            // the second claim, the last step before the respawn: the request still ours, or nothing runs
            "elif ! { mv -n $taken $running 2>/dev/null; [ -f $running ] && [ ! -e $taken ]; }; then echo '$tok REVOKED'; " +
            "else printf -v SWQC '%q' \"\$SWCWD\"; SWLAUNCH=${sq(launch)}; " +
            "printf -v SWRUN 'bash -lc %q' \"${unset}cd -- \$SWQC && \$SWLAUNCH\"; " +
            "if $tm respawn-pane -k -t \"\$P\" 'bash -l' 2>/dev/null; then sleep 0.4; " +
            "if $type || { sleep 0.5; $type; }; then echo '$tok RESPAWNED'; else echo '$tok TYPEFAIL'; fi; " +
            "else echo '$tok RESPAWNFAIL'; fi; fi; fi; fi"
        return "if ! grep -q '\"emailAddress\"' $cfg 2>/dev/null; then echo '$tok NOLOGIN'; " +
            "else " + ReplyGuard.idleOrLimitedThenCommand(tab.tmux, claudeSessionId, then) + "; fi"
    }

    /**
     * Reads `/proc/$PID/cmdline` (`$PID` replaced by the caller) up to `--`: `SWD` 1 for `--dangerously-skip-permissions`,
     * `SWA` 1 for `--allow-dangerously-skip-permissions`, the first `--permission-mode` in `SWPM`, `--model` in `SWMO`,
     * `--resume`/`--session-id` in `SWSID` (each also as `--x=v`).
     */
    private const val ARGS_READ = "SWD=0; SWA=0; SWPM=; SWMO=; SWSID=; SWNX=; " +
        "while IFS= read -r -d '' a; do " +
        "case \"\$SWNX\" in pm) [ -z \"\$SWPM\" ] && SWPM=\$a; SWNX=; continue;; mo) [ -z \"\$SWMO\" ] && SWMO=\$a; SWNX=; continue;; " +
        "id) [ -z \"\$SWSID\" ] && SWSID=\$a; SWNX=; continue;; esac; " +
        "case \"\$a\" in --) break;; --dangerously-skip-permissions) SWD=1;; --allow-dangerously-skip-permissions) SWA=1;; " +
        "--permission-mode) SWNX=pm;; --permission-mode=*) [ -z \"\$SWPM\" ] && SWPM=\${a#*=};; " +
        "--model) SWNX=mo;; --model=*) [ -z \"\$SWMO\" ] && SWMO=\${a#*=};; " +
        "--resume|--session-id) SWNX=id;; --resume=*|--session-id=*) [ -z \"\$SWSID\" ] && SWSID=\${a#*=};; esac; " +
        "done < \"/proc/\$PID/cmdline\"; "

    /** How the switch itself ended ([switchScript] on the server). */
    sealed interface SwitchRun {
        /** The pane was respawned and the launch line typed. */
        data object Ok : SwitchRun
        /** Working, a draft, a background task without a limit: nothing touched, the request goes back (A3). */
        data class Busy(val why: String) : SwitchRun
        /** Refused before the respawn for a reason that may pass later or elsewhere: given back, no result (A3). */
        data class Refused(val why: String) : SwitchRun
        /** Final `ok:false`; [why] is one of [ERROR_CODES], alone or as `<code>: <detail>`. */
        data class Failed(val why: String) : SwitchRun
        /** The run's end was not seen: it may have respawned or not (`ok:null`, the server decides from the process). */
        data object Unknown : SwitchRun
    }

    /**
     * The contract's error codes (dodatek po review, „Kontrakt: kódy chyb“): `error` is `<code>` or `<code>: <detail>`;
     * the server takes the token before the first `:`. `mismatch` carries `mode <class>`, `model <m>`, `conversation`,
     * `panes` or `flags`; `notallowed` the bar ([notAllowed]); `unknown` is the `ok:null` result.
     */
    /** [SwitchRun.Refused] of a run whose second claim (`.taken` → `.running`) found the request gone. */
    const val REVOKED = "revoked (claim gone)"

    val ERROR_CODES = setOf("nologin", "mismatch", "notallowed", "respawnfail", "typefail", "transcript", "unknown")

    fun parseSwitch(stdout: String?): SwitchRun {
        val parsed = stdout?.let { StdinScript.parse(it) }
        // the launcher printed __CR_TRUNCATED__: the stdin did not arrive whole and NOTHING of the body ran (A8)
        if (parsed is StdinScript.Outcome.Incomplete && stdout != null && stdout.lineSequence().any { it.trim() == StdinScript.TRUNCATED }) {
            return SwitchRun.Refused("truncated")
        }
        val done = parsed as? StdinScript.Outcome.Completed ?: return SwitchRun.Unknown
        val lines = done.out.lineSequence().map { it.trim() }
        lines.lastOrNull { it.startsWith("$SWITCH_TOKEN ") }?.removePrefix("$SWITCH_TOKEN ")?.let { t ->
            return when {
                t == "RESPAWNED" -> SwitchRun.Ok
                t == "NOLOGIN" -> SwitchRun.Failed("nologin")
                t.startsWith("MISMATCH ") -> SwitchRun.Failed("mismatch: " + t.removePrefix("MISMATCH").trim())
                t == "RESPAWNFAIL" || t == "TYPEFAIL" || t == "TRANSCRIPT" -> SwitchRun.Failed(t.lowercase())
                // the event changed between the check and the respawn: the user typed meanwhile (A12)
                t == "BUSY" -> SwitchRun.Busy("event changed")
                t == "NOCLAUDE" || t == "NOCWD" || t == "NOPANE" -> SwitchRun.Refused(t.lowercase())
                // `.taken` gone before the second claim: jarvis-d decided the request already — nothing ran, no result
                t == "REVOKED" -> SwitchRun.Refused(REVOKED)
                else -> SwitchRun.Unknown
            }
        }
        return when (val why = ReplyGuard.idleCheckResult(done.out)) {
            // IDLE printed and then nothing: the relaunch part broke off somewhere — it may have respawned
            null -> SwitchRun.Unknown
            RefuseReason.PROMPT_CHANGED, RefuseReason.DRAFT_IN_INPUT -> SwitchRun.Busy(why.name)
            else -> SwitchRun.Refused(why.name.lowercase())
        }
    }

    /**
     * B7 and A9: which account the claude process under [tmux]'s panes runs on (its OWN `CLAUDE_CONFIG_DIR`, from
     * `/proc/<pid>/environ`) and which conversation it was started with. A periodic read (dodatek A1: the caller passes
     * `periodic = true` — a POLL permit, no fresh handshake). Prints `__cr_proc__ <dir|__DEFAULT__> <uuid|->` or
     * `__cr_noclaude__`.
     */
    fun probeCommand(tmux: String): String {
        require(TmuxNameParser.isPlausibleName(tmux))
        return "for P0 in \$(timeout 3 tmux -u list-panes -s -t ${sq("=$tmux:")} -F '#{pane_pid}' 2>/dev/null); do " +
            "for PID in \$P0 \$(pgrep -P \$P0 2>/dev/null) \$(for c in \$(pgrep -P \$P0 2>/dev/null); do pgrep -P \$c 2>/dev/null; done); do " +
            "if [ \"\$(cat /proc/\$PID/comm 2>/dev/null)\" = claude ]; then " +
            "D=\$(tr '\\0' '\\n' < /proc/\$PID/environ 2>/dev/null | sed -n 's/^CLAUDE_CONFIG_DIR=//p' | head -n 1); " +
            ARGS_READ + "printf '__cr_proc__ %s %s\\n' \"\${D:-__DEFAULT__}\" \"\${SWSID:--}\"; exit 0; fi; done; done; echo __cr_noclaude__"
    }

    /** [probeCommand]'s answer; null = no answer (nothing known). */
    fun parseProbe(out: String?): ProcessReading? {
        val line = out?.lineSequence()?.map { it.trim() }?.firstOrNull { it.startsWith("__cr_proc__ ") || it == "__cr_noclaude__" } ?: return null
        if (line == "__cr_noclaude__") return ProcessReading.NoClaude
        val rest = line.removePrefix("__cr_proc__ ")
        val id = rest.substringAfterLast(' ').takeUnless { it == "-" || !SESSION_ID.matches(it) }
        return ProcessReading.Running(AccountService.parseSessionAccountSlug(rest.substringBeforeLast(' ')), id)
    }
}

/** What runs in a session's pane ([SessionSwitch.probeCommand]). */
sealed interface ProcessReading {
    /** A claude process on [slug] (null = the default login) that was started with `--resume`/`--session-id` [conversation]. */
    data class Running(val slug: String?, val conversation: String?) : ProcessReading
    /** The pane holds no claude (a bare shell after `end`, a dead pane). */
    data object NoClaude : ProcessReading
}

/** What one request or result did on a [SessionSwitchAgent] tick (tests and the log). */
sealed interface SessionSwitchOutcome {
    data class Unread(val serverId: String) : SessionSwitchOutcome
    data class Expired(val id: String) : SessionSwitchOutcome
    /** The request names a session this device has no tab of: another client's to take. */
    data class NotHere(val id: String) : SessionSwitchOutcome
    /** B2: refused before any claim ([why]); the request stays for another device or a later tick. */
    data class Skipped(val id: String, val why: String) : SessionSwitchOutcome
    data class Unapproved(val id: String) : SessionSwitchOutcome
    data class LostClaim(val id: String) : SessionSwitchOutcome
    /** A3: claimed, then refused before the respawn; put back ([returned] false = it had expired and stays taken). */
    data class GivenBack(val id: String, val why: String, val returned: Boolean) : SessionSwitchOutcome
    /** [ok] null = unknown (the run's end was not seen). */
    data class Switched(val id: String, val ok: Boolean?, val error: String?) : SessionSwitchOutcome
    data class Aligned(val sessionId: String, val to: String) : SessionSwitchOutcome
}

/**
 * The client side of kontrakt A, platform-free: every effect is a function, so the whole flow is a test.
 * One [tick] polls every server this device has a tab on ([servers]) with ONE periodic exec each (B1), takes the
 * requests for its own tabs (B2 refusals before any claim, B3 bars, the switch, B6) and aligns its tabs to the `ok:true`
 * results of other devices (B7). [run] executes on a server (`periodic` = a POLL permit, no fresh handshake, skipped
 * when none is free); [switchNow] runs [SessionSwitch.switchScript]; [applyOk] changes the model after
 * [SessionSwitch.SwitchRun.Ok] only (and after an unknown run the process probe confirms, A9); [align] moves a tab to a
 * result's account once the process probe ([SessionSwitch.probeCommand], periodic) read it there — true = aligned (the
 * caller pushes), false = declined (the user's own switch is pending, the row changed).
 */
class SessionSwitchAgent(
    private val installId: () -> String,
    private val servers: () -> Set<String>,
    private val run: suspend (serverId: String, cmd: String, periodic: Boolean) -> String?,
    private val tabs: () -> List<SessionSwitchTab>,
    /** App-side: null = no dialog announced for the session; else why not (dodatek B4: never `voiceCheck`). */
    private val appCheck: (sessionId: String) -> String?,
    private val switchNow: suspend (tab: SessionSwitchTab, req: SessionSwitchRequest) -> SessionSwitch.SwitchRun,
    private val applyOk: suspend (tab: SessionSwitchTab, req: SessionSwitchRequest) -> Unit,
    private val align: suspend (tab: SessionSwitchTab, to: String) -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** Request id → when this device gave it back (A3: not again within [SessionSwitch.RETRY_MS]). */
    private val givenBack = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** tmux name → the newest switch id carried out, aligned to or settled (ids sort by time). */
    private val alignedTo = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Result id → (probes answered without the process on a slug, the earliest next probe, when this device first wanted
     * to probe it): dodatek A1, at most [ALIGN_TRIES] answered probes and [ALIGN_GIVE_UP_MS] per result.
     */
    private val alignTries = java.util.concurrent.ConcurrentHashMap<String, Triple<Int, Long, Long>>()

    private val day = java.util.concurrent.atomic.AtomicLong(-1)
    private val today = java.util.concurrent.atomic.AtomicInteger(0)

    /** Switches carried out today (ok or unknown), for [SessionSwitch.DAILY_MAX]. */
    val switchesToday: Int get() = if (day.get() == clock() / DAY_MS) today.get() else 0

    suspend fun tick(): List<SessionSwitchOutcome> = servers().flatMap { tickServer(it, claim = true) }

    /**
     * B7 before a manifest push of [serverId] (dodatek A6): one poll, every push — a result another device wrote after
     * this device's last read cannot be known without reading, so no time window skips it — then the alignment of any
     * newer `ok:true` (never a claim here). No tab on the server = nothing to check, no exec.
     */
    suspend fun confirmBeforePush(serverId: String) {
        if (tabs().none { it.serverId == serverId }) return
        tickServer(serverId, claim = false)
    }

    private suspend fun tickServer(serverId: String, claim: Boolean): List<SessionSwitchOutcome> {
        val p = SessionSwitch.parsePoll(run(serverId, SessionSwitch.POLL, true)) ?: return listOf(SessionSwitchOutcome.Unread(serverId))
        val out = mutableListOf<SessionSwitchOutcome>()
        if (claim) for (req in p.requests) out += consider(serverId, req, p.serverNowMs)
        for (d in p.done) alignDone(serverId, d)?.let { out += it }
        return out
    }

    /** Dodatek B2: the refusals before any claim — the request stays for another device or a later tick. */
    private fun localRefusal(req: SessionSwitchRequest, tab: SessionSwitchTab): String? = when {
        tab.jarvis -> "jarvis"
        tab.userSwitchPending -> "the user's own account switch is pending"
        tab.closing -> "closing"
        tab.renameUncertain -> "rename not settled"
        req.claudeSessionId == null || req.claudeSessionId != tab.claudeSessionId -> "conversation mismatch"
        else -> null
    }

    private suspend fun consider(serverId: String, req: SessionSwitchRequest, serverNow: Long?): SessionSwitchOutcome {
        if (serverNow == null || serverNow >= req.expires) return SessionSwitchOutcome.Expired(req.id)
        val tab = tabs().firstOrNull { it.serverId == serverId && it.tmux == req.tmux } ?: return SessionSwitchOutcome.NotHere(req.id)
        localRefusal(req, tab)?.let { return SessionSwitchOutcome.Skipped(req.id, it) }
        givenBack[req.id]?.let { if (clock() - it < SessionSwitch.RETRY_MS) return SessionSwitchOutcome.Skipped(req.id, "given back < 60 s ago") }
        if (switchesToday >= SessionSwitch.DAILY_MAX) return SessionSwitchOutcome.Skipped(req.id, "${SessionSwitch.DAILY_MAX} switches today")
        val claim = SessionSwitch.parseClaim(run(serverId, SessionSwitch.claimCommand(req), false))
        val taken = when (claim) {
            is SessionSwitch.Claim.Taken -> claim
            SessionSwitch.Claim.Expired -> return SessionSwitchOutcome.Expired(req.id)
            SessionSwitch.Claim.Unapproved -> return SessionSwitchOutcome.Unapproved(req.id).also { log("${req.id}: not approved in the ledger — not taken") }
            SessionSwitch.Claim.Lost, SessionSwitch.Claim.Unread -> return SessionSwitchOutcome.LostClaim(req.id)
        }
        // the file changed between the read and the mv, or its end was not seen: not what was decided on — back it goes
        if (taken.request != req) return giveBack(serverId, req, "taken content differs")
        SessionSwitch.notAllowed(req, tab, taken.policies, taken.accounts)?.let { why ->
            if (why == SessionSwitch.POLICY_UNREADABLE) return giveBack(serverId, req, why)
            writeResult(serverId, req, false, why)
            return SessionSwitchOutcome.Switched(req.id, false, why).also { log("${req.id}: $why") }
        }
        appCheck(tab.sessionId)?.let { return giveBack(serverId, req, "busy: $it") }
        // `why` is the server's text: no control characters into the log (a decoded `\n` would forge a log line, A13)
        log("${req.id}: moving ${tab.tmux} ${req.from ?: "?"} → ${req.to} (${req.why?.filterNot { it.isISOControl() } ?: "-"})")
        val r = try {
            switchNow(tab, req)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SessionSwitch.SwitchRun.Unknown.also { log("${req.id}: switch threw ${e::class.simpleName}") }
        }
        return when (r) {
            is SessionSwitch.SwitchRun.Busy -> giveBack(serverId, req, "busy: ${r.why}")
            is SessionSwitch.SwitchRun.Refused -> giveBack(serverId, req, r.why)
            is SessionSwitch.SwitchRun.Failed -> {
                writeResult(serverId, req, false, r.why)
                SessionSwitchOutcome.Switched(req.id, false, r.why)
            }
            SessionSwitch.SwitchRun.Ok -> {
                count()
                alignedTo.merge(tab.tmux, req.id) { a, b -> maxOf(a, b) }
                applyOk(tab, req)
                writeResult(serverId, req, true, null)
                SessionSwitchOutcome.Switched(req.id, true, null)
            }
            SessionSwitch.SwitchRun.Unknown -> {
                count()
                writeResult(serverId, req, null, "unknown")
                confirmUnknown(serverId, tab, req)
                SessionSwitchOutcome.Switched(req.id, null, "unknown")
            }
        }
    }

    /**
     * Dodatek A9: after an unknown run ONE probe of the process (periodic). Running on the target with this
     * conversation = it did respawn: the tab, storage, push and usage poller follow as after Ok. The `ok:null` result
     * stays as written (jarvis-d decides from the process itself).
     */
    private suspend fun confirmUnknown(serverId: String, tab: SessionSwitchTab, req: SessionSwitchRequest) {
        val p = SessionSwitch.parseProbe(run(serverId, SessionSwitch.probeCommand(tab.tmux), true)) as? ProcessReading.Running ?: return
        if (p.slug != SessionSwitch.accountSlugOf(req.to) || p.conversation == null || p.conversation != req.claudeSessionId) return
        log("${req.id}: the run's end was not seen, but ${tab.tmux} runs on ${req.to} — the tab follows")
        alignedTo.merge(tab.tmux, req.id) { a, b -> maxOf(a, b) }
        applyOk(tab, req)
    }

    private fun count() {
        val d = clock() / DAY_MS
        if (day.getAndSet(d) != d) today.set(0)
        today.incrementAndGet()
    }

    private suspend fun giveBack(serverId: String, req: SessionSwitchRequest, why: String): SessionSwitchOutcome {
        val returned = run(serverId, SessionSwitch.returnCommand(req.id), false)?.contains("__cr_returned__") == true
        givenBack[req.id] = clock()
        log("${req.id}: $why — ${if (returned) "put back" else "not put back (expired or no answer)"}, no result")
        return SessionSwitchOutcome.GivenBack(req.id, why, returned)
    }

    private suspend fun writeResult(serverId: String, req: SessionSwitchRequest, ok: Boolean?, error: String?) {
        val json = SessionSwitch.resultJson(req, installId(), clock(), ok, error)
        val out = run(serverId, SessionSwitch.resultCommand(req.id, json), false)
        if (out?.contains("__cr_ok__") != true) log("${req.id}: ${req.id}.result.json not written")
    }

    private fun settle(tmux: String, id: String) {
        alignedTo.merge(tmux, id) { a, b -> maxOf(a, b) }
        alignTries.remove(id)
    }

    /**
     * B7: another device's `ok:true` — this device's tab of that tmux follows, once per newer id, no restart, and only
     * when the process probe reads the process on the target (a result read after an app restart or after the user
     * moved the session again never overrides what runs). The probe is periodic (A1); a probe answered without a
     * process on a slug (no claude in the pane, an answer that says nothing) is retried after [ALIGN_RETRY_MS], doubled,
     * and after [ALIGN_TRIES] the result is settled with the tab unchanged. A probe that got no answer at all (`run`
     * null: the periodic exec skipped for want of a POLL permit, no route) is no try (dodatek po ověření W2) — it is
     * asked again next tick, and [ALIGN_GIVE_UP_MS] after the first wanted probe the result is settled all the same.
     */
    private suspend fun alignDone(serverId: String, d: SessionSwitchDone): SessionSwitchOutcome? {
        val seen = alignedTo[d.tmux]
        if (seen != null && d.id <= seen) return null
        val tab = tabs().firstOrNull { it.serverId == serverId && it.tmux == d.tmux } ?: return null
        val target = SessionSwitch.accountSlugOf(d.to)
        if (tab.accountSlug == target) return null.also { settle(d.tmux, d.id) }
        val tried = alignTries[d.id]
        val first = tried?.third ?: clock()
        if (clock() - first >= ALIGN_GIVE_UP_MS) {
            settle(d.tmux, d.id)
            log("${d.id}: ${d.tmux} not read on ${d.to} within ${ALIGN_GIVE_UP_MS / 60_000} min — settled, the tab stays")
            return null
        }
        if (tried != null && clock() < tried.second) return null
        val out = run(serverId, SessionSwitch.probeCommand(d.tmux), true)
            // no answer at all (skipped for want of a permit): no try, asked again next tick
            ?: return null.also { alignTries[d.id] = Triple(tried?.first ?: 0, tried?.second ?: 0L, first) }
        when (val p = SessionSwitch.parseProbe(out)) {
            is ProcessReading.Running -> if (p.slug != target) return null.also { settle(d.tmux, d.id) }
            null, ProcessReading.NoClaude -> {
                val n = (tried?.first ?: 0) + 1
                if (n >= ALIGN_TRIES) {
                    settle(d.tmux, d.id)
                    log("${d.id}: ${d.tmux} not read on ${d.to} after $n probes — settled, the tab stays")
                } else {
                    alignTries[d.id] = Triple(n, clock() + (ALIGN_RETRY_MS shl (n - 1)), first)
                }
                return null
            }
        }
        settle(d.tmux, d.id)
        val r = try {
            align(tab, d.to)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false.also { log("${d.id}: align threw ${e::class.simpleName}") }
        }
        if (!r) return null
        log("aligned ${tab.tmux} to ${d.to} after switch ${d.id} (no restart)")
        return SessionSwitchOutcome.Aligned(tab.sessionId, d.to)
    }

    private fun log(msg: String) = FileLogger.log("SessionSwitch", msg)

    companion object {
        /** Answered process probes per `ok:true` result without the process on a slug before it is settled (A1). */
        const val ALIGN_TRIES = 3

        /** A result whose probe got no answer this long after the first wanted probe is settled, the tab unchanged (W2). */
        const val ALIGN_GIVE_UP_MS = 30 * 60_000L

        /** The wait after the first probe without an answer; doubled after the second. */
        const val ALIGN_RETRY_MS = 60_000L
        private const val DAY_MS = 86_400_000L
    }
}
