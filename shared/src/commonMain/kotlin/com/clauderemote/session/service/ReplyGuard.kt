package com.clauderemote.session.service

import com.clauderemote.model.SessionActivity
import com.clauderemote.ui.sendableText

/** What a reply from outside the app (phone notification, watch) answers. */
enum class PromptKind {
    /** Claude finished a turn (a Stop marker names it) and sits at its input box. */
    READY,
    /** A tool permission dialog, or a selector the screen cannot tell apart from one. Only Ano/Ne answers it. */
    PERMISSION,
    /** An AskUserQuestion (hook `ask`): Ano/Ne or a typed answer. */
    QUESTION,
    /**
     * No prompt at all: an instruction for a session that is working (Claude Code queues it) or
     * idle without a known completion. Allowed only when the server's event log vouches for it.
     */
    INSTRUCTION,
}

/**
 * Identity of the prompt an actionable notification (phone alert, watch notification, watch
 * detail screen) was raised for. [key] is the notify event key ([NotifyKeys]): one hook `perm` /
 * `ask`, one screen detection, one Stop marker. A reply carries it back so the phone can tell
 * whether the session still shows THAT prompt before typing anything into it.
 */
data class PromptFingerprint(val key: String, val kind: PromptKind) {
    /** One string, so it fits an Intent extra and the watch wire models unchanged in shape. */
    fun encode(): String = "${kind.name}:$key"

    companion object {
        /** null for anything that is not an [encode] result: a reply without an identity fails closed. */
        fun decode(s: String?): PromptFingerprint? {
            if (s == null) return null
            val i = s.indexOf(':')
            if (i <= 0 || i == s.length - 1) return null
            val kind = PromptKind.entries.firstOrNull { it.name == s.substring(0, i) } ?: return null
            return PromptFingerprint(s.substring(i + 1), kind)
        }
    }
}

/** Why a reply was not sent, with the short Czech text the phone or the watch shows for it. */
enum class RefuseReason(val message: String) {
    /** The watch app predates prompt identities and sends none. */
    WATCH_OUTDATED("Aktualizuj aplikaci na hodinkách"),
    /** The notification names no prompt (an event the app could not identify). */
    NO_PROMPT("Na tohle odpověď poslat nejde – otevři aplikaci"),
    NOT_CONNECTED("Session není připojená"),
    PROMPT_CHANGED("Dotaz se mezitím změnil – otevři aplikaci"),
    /** Several dialogs wait at once: the newest event need not name the one on the screen. */
    SEVERAL_DIALOGS("Čeká víc dotazů najednou – otevři aplikaci"),
    /** Free text for a permission dialog: Enter would pick its default "Yes". */
    YES_NO_ONLY("Na schválení odpověz Ano/Ne"),
    /** The server could not confirm the prompt: the exec never ran, or nothing names a Stop marker. */
    NOT_VERIFIABLE("Stav session nejde ověřit – otevři aplikaci"),
    /** No hook event can vouch for it: a server without hooks (or switched off), a dialog only the screen saw. */
    NO_HOOKS("Bez hooků nejde ověřit – odpověz v aplikaci"),
    /** This prompt already got an answer from here (a repeated Ano, phone and watch at once). */
    ALREADY_ANSWERED("Už odpovězeno"),
    /** The exec broke off after the keys may have gone out: saying "not sent" would invite a second one. */
    MAYBE_SENT("Možná odesláno – zkontroluj v aplikaci"),
    /** The text went in, but the prompt moved before Enter: it waits in the input, unsent. */
    TYPED_NOT_SENT("Text je napsaný, ale neodeslaný – dokonči v aplikaci"),
    /** Neither Claude's input box nor the question the text answers is on the screen (a dialog, a panel, a pane scrolled back). Nothing typed. */
    NO_INPUT_BOX("Terminál teď text nepřijme, nic se nenapsalo – otevři aplikaci"),
    /** Jarvis' conversation mode (F5a): his input box holds a draft (or could not be read), so nothing is typed. */
    DRAFT_IN_INPUT("Ve vstupu je rozepsaný text – dokonči ho v aplikaci"),
    /** The tab's last connection may still deliver what was typed into it: it would come behind this answer. */
    OLD_INPUT("Staré spojení ještě dobíhá – zkus to za chvíli"),
    /** Android restarted the process only to deliver the answer: there is no connection, and nothing is sent later. */
    APP_NOT_RUNNING("Aplikace neběží – otevři ji a odpověz"),
}

/**
 * What the server's own event log must still say right before the keys go in
 * ([ReplyGuard.serverCommand]): the app's view of the session can lag behind it.
 */
sealed interface ServerExpectation {
    /** The newest `claude-remote-ev` line of the pane is this very `perm` / `ask`. */
    data class Dialog(val ev: String, val atMs: Long) : ServerExpectation
    /** The newest line is a `stop`; with no v2 line at all, the newest legacy Stop marker is at least [stopEpochSec]. */
    data class Ready(val stopEpochSec: Long) : ServerExpectation
    /** The newest line is a `stop` (v2 only). */
    data object Idle : ServerExpectation
    /** The newest line exists and is not a `perm` / `ask` (v2 only). */
    data object Working : ServerExpectation
    /**
     * F5f (dodatek B4): idle, or stopped by a usage limit. `stop` without background tasks and `start` pass as for
     * [Idle]; `work` and `stop bg` pass only when the tail of the transcript of [claudeSessionId] ends at an assistant
     * record with `"error":"rate_limit"` and no user or assistant record after it (the Stop hook never fires on a
     * limit: the session's last event stays `work`). `perm`, `ask`, `end` and anything else never pass.
     */
    data class IdleOrLimited(val claudeSessionId: String) : ServerExpectation
}

/**
 * Decides whether a reply given from outside the app (the notification's inline reply, the
 * watch) may be typed into the session. Every session runs in yolo mode, so a permission
 * dialog is the last safety gate: an "Ano" written for command A must never approve command B
 * that took A's place while the notification sat on the wrist. Anything unknown fails closed.
 *
 * Two stages: [check] against the app's state, then [serverCommand], which checks the server's
 * event log and sends the keys in the same shell, so nothing the phone has not read yet can
 * slip in between.
 */
object ReplyGuard {
    enum class Reply {
        /** Free text, followed by Enter. */
        TEXT,
        /** The watch's Ano/Ne: a dialog answer. */
        APPROVE,
    }

    sealed interface Verdict {
        data class Send(val expect: ServerExpectation) : Verdict
        data class Refuse(val reason: RefuseReason, val detail: String) : Verdict
    }

    /** Key of a [PromptKind.INSTRUCTION] prompt, which no event names. */
    const val INSTRUCTION_KEY = "instruction"

    private fun refuse(reason: RefuseReason, detail: String) = Verdict.Refuse(reason, detail)

    private fun PromptKind.isDialog() = this == PromptKind.PERMISSION || this == PromptKind.QUESTION

    /**
     * [notified]: the prompt the user answered (from the notification or the watch row).
     * [current]: the newest prompt the session announced, null once it went back to work.
     * [activity]: the session's current activity. [deliverable]: the session's transport is up;
     * with it down the app's view of the session is stale.
     */
    internal fun check(
        notified: PromptFingerprint?,
        current: PromptTokens.Current?,
        activity: SessionActivity?,
        deliverable: Boolean,
        reply: Reply,
    ): Verdict {
        if (notified == null) return refuse(RefuseReason.NO_PROMPT, "the reply names no prompt")
        if (!deliverable) return refuse(RefuseReason.NOT_CONNECTED, "the session is not connected")
        return when (notified.kind) {
            PromptKind.PERMISSION, PromptKind.QUESTION -> when {
                // Text + Enter in a permission selector picks its default, "Yes".
                notified.kind == PromptKind.PERMISSION && reply == Reply.TEXT ->
                    refuse(RefuseReason.YES_NO_ONLY, "free text for a permission dialog")
                activity != SessionActivity.APPROVAL_NEEDED ->
                    refuse(RefuseReason.PROMPT_CHANGED, "no dialog is open now ($activity)")
                current == null || !current.names(notified.key) ->
                    refuse(RefuseReason.PROMPT_CHANGED, "another prompt is open now (${current?.prompt?.key})")
                else -> current.hookEvent()?.let { (ev, at) -> Verdict.Send(ServerExpectation.Dialog(ev, at)) }
                    // A dialog only the screen saw: the server log cannot confirm it.
                    ?: refuse(RefuseReason.NO_HOOKS, "no hook event names this dialog")
            }
            PromptKind.READY -> when {
                reply != Reply.TEXT -> refuse(RefuseReason.PROMPT_CHANGED, "a dialog answer for a finished turn")
                activity != SessionActivity.WAITING_FOR_INPUT ->
                    refuse(RefuseReason.PROMPT_CHANGED, "the session is not at its input prompt ($activity)")
                current != null && current.prompt.kind.isDialog() ->
                    refuse(RefuseReason.PROMPT_CHANGED, "a dialog was announced last (${current.prompt.key})")
                // A later completion is fine too (the server checks that the session is idle), so
                // the key only has to name a real Stop marker.
                else -> NotifyKeys.stopEpochSec(notified.key)?.let { Verdict.Send(ServerExpectation.Ready(it)) }
                    ?: refuse(RefuseReason.NOT_VERIFIABLE, "no Stop marker names this prompt")
            }
            PromptKind.INSTRUCTION -> when {
                reply != Reply.TEXT -> refuse(RefuseReason.PROMPT_CHANGED, "a dialog answer without a dialog")
                current != null && current.prompt.kind.isDialog() ->
                    refuse(RefuseReason.PROMPT_CHANGED, "a dialog was announced last (${current.prompt.key})")
                // Claude Code queues text typed while it works.
                activity == SessionActivity.WORKING -> Verdict.Send(ServerExpectation.Working)
                activity == SessionActivity.WAITING_FOR_INPUT -> Verdict.Send(ServerExpectation.Idle)
                else -> refuse(RefuseReason.PROMPT_CHANGED, "the session takes no input now ($activity)")
            }
        }
    }

    /**
     * Jarvis' conversation mode (F5a, decision 14d/14e): a spoken instruction goes in only while Jarvis is idle at his
     * prompt — never queued behind a running turn (the answer read aloud would belong to another question), never
     * into a dialog (a spoken "ano" must never approve a permission or answer a question). Stricter than an
     * [PromptKind.INSTRUCTION] from the watch, which a working session takes too; the server then checks the same
     * [ServerExpectation.Idle] and, with `emptyInput`, that his input box holds no draft.
     */
    internal fun voiceCheck(current: PromptTokens.Current?, activity: SessionActivity?, deliverable: Boolean): Verdict = when {
        !deliverable -> refuse(RefuseReason.NOT_CONNECTED, "the session is not connected")
        current != null && current.prompt.kind.isDialog() ->
            refuse(RefuseReason.PROMPT_CHANGED, "a dialog was announced last (${current.prompt.key})")
        // IDLE = connected, nothing heard since the (re)attach: every reconnect, every app update sets it, and a quiet
        // Jarvis keeps it until his next turn (2026-11-11: the conversation mode answered only "nemůže přijmout").
        // It claims no turn either way; the server decides with the hook (stop/start = idle) and the empty box.
        activity != SessionActivity.WAITING_FOR_INPUT && activity != SessionActivity.IDLE ->
            refuse(RefuseReason.PROMPT_CHANGED, "not idle at the prompt ($activity)")
        else -> Verdict.Send(ServerExpectation.Idle)
    }

    /**
     * The prompt a view of the session offers a reply to (the watch row, captured again when the
     * user starts answering): [notified] when it agrees with [activity], an instruction for a
     * working or an unannounced idle session, nothing for an approval nobody announced.
     */
    fun promptShown(notified: PromptFingerprint?, activity: SessionActivity?): PromptFingerprint? = when (activity) {
        SessionActivity.WAITING_FOR_INPUT -> notified?.takeIf { it.kind == PromptKind.READY }
            ?: PromptFingerprint(INSTRUCTION_KEY, PromptKind.INSTRUCTION)
        SessionActivity.APPROVAL_NEEDED -> notified?.takeIf { it.kind.isDialog() }
        SessionActivity.WORKING -> PromptFingerprint(INSTRUCTION_KEY, PromptKind.INSTRUCTION)
        else -> null
    }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Output token of [serverCommand]. */
    const val SERVER_TOKEN = "CR_REPLY"

    /**
     * One shell command that checks the pane's newest hook event against [expect] and, only if
     * it matches, types [text] into the MAIN pane of tmux session [tmux] (the first pane of
     * `list-panes -s`: the one whose Claude writes the events; a split or a teammate pane is
     * never the target) and presses Enter. Check and keys run in the same shell on the server,
     * so the gap between them is milliseconds instead of a round trip.
     *
     * [approve] (`y` / `n`): one key, checked against the screen. Free text goes in as a paste and Enter follows once it is
     * seen, each only while the input box (or the question it answers) is on the screen, looked at in the same tmux call ([TEXT]).
     *
     * [emptyInput] (Jarvis' conversation mode): right before the first key the pane is captured and its input box must
     * be empty, as [InputBoxAwk] reads it. A draft prints `CR_REPLY DRAFT` and nothing is typed: the spoken text would be glued to
     * whatever was typed there. No empty box to be seen (a dialog, another screen, shell mode, a draft whose first row is scrolled away) is `NOBOX`.
     *
     * `claude-remote-ev <EV> <name_b64> <epoch_ms> <pid> <extra_b64>` lines come from
     * [HookCommands.EVENTS_PATH]; legacy Stop markers (`claude-remote-notify <name> <epoch_s>`)
     * from both marker files the notify watcher tails (the newest epoch wins). A switched-off or
     * full events file counts as "no hooks". Prints `CR_REPLY SENDING` before the first key and
     * then `CR_REPLY SENT`, or one of `STALE|STALE_TYPED|QUEUED|UNPROVEN|NOBOX|NOHOOKS|NOPANE|DRAFT|FAILED|CLAIMED|NOCLAIM`. For bash, on
     * stdin ([StdinScript]): the checks and the text outgrow an exec request.
     *
     * [once] (the voice assistant): of two devices that send one message only one types it; the other one gets `CLAIMED`, asked before
     * everything else and again before every refusal: the text the first one typed is what makes the session busy or its input full, and it
     * may have come after the first question. How the claim is taken: [TEXT].
     */
    // Spelled out at every call, not kept in a shell variable: an unquoted `$TM` is not
    // word-split by zsh, and the login shell of the exec is the server's choice.
    private const val TMUX_CAPPED = "timeout -k 1 2 tmux -u"

    /** One message of the voice assistant: [id] names it on the server, [again] = the user's own word to send it once more. */
    data class Once(val id: String, val again: Boolean = false) {
        init { require(ID.matches(id)) { "not an id" } }

        private companion object { val ID = Regex("[A-Za-z0-9-]{1,80}") }
    }

    /** Where the claims of [Once] lie: an empty directory each, `mkdir` makes it for one of those who ask. */
    internal const val CLAIMS_PATH = ".claude-remote/voice/sends"

    private fun claim(once: Once) = "\"\$HOME/$CLAIMS_PATH/${once.id}\""

    /** `again` = the user knows that somebody may have typed it: the claim does not stop it. */
    private fun asksForClaim(once: Once?) = once != null && !once.again

    /** Asks whether somebody has taken the claim of [once], without taking it; [claimResult] reads the answer. */
    fun claimCommand(once: Once): String = "if [ -d ${claim(once)} ]; then echo '$SERVER_TOKEN CLAIMED'; else echo '$SERVER_TOKEN FREE'; fi"

    /** null = the server did not say. */
    fun claimResult(output: String?): Boolean? = when {
        output == null -> null
        output.lineSequence().any { it.trim() == "$SERVER_TOKEN CLAIMED" } -> true
        output.lineSequence().any { it.trim() == "$SERVER_TOKEN FREE" } -> false
        else -> null
    }

    fun serverCommand(
        tmux: String, expect: ServerExpectation, text: String, approve: Boolean = false, emptyInput: Boolean = false, once: Once? = null,
    ): String = build(tmux, expect, text, approve, emptyInput, checkOnly = false, once = once)

    /**
     * F5d: the same checks as [serverCommand] with `emptyInput` against an idle session — the last hook event is
     * `stop`/`start`, the pane exists, its input box is empty — and NO key: prints `CR_REPLY IDLE` when all hold, else
     * the token that failed (`STALE|NOHOOKS|NOPANE|DRAFT`). The Jarvis account switch asks it right before it
     * restarts his pane.
     */
    fun idleCheckCommand(tmux: String): String = build(tmux, ServerExpectation.Idle, "", approve = false, emptyInput = true, checkOnly = true)

    /**
     * F5d (rev HIGH-1): [idleCheckCommand], and [then] runs in the SAME shell right after `CR_REPLY IDLE` — never
     * otherwise — with `$P` set to the pane the check read (the first pane of the session, the one every checked reply
     * types into). Nothing can slip between the check and [then] but the few ms of the shell itself.
     */
    fun idleThenCommand(tmux: String, then: String): String =
        build(tmux, ServerExpectation.Idle, "", approve = false, emptyInput = true, checkOnly = true, onIdle = then)

    /**
     * F5f (dodatek B4): [idleThenCommand] with [ServerExpectation.IdleOrLimited] — a session stopped by a usage limit
     * (last event `work` or `stop bg`, the transcript ending at the `rate_limit` record) passes too. Prints
     * `CR_REPLY IDLE` and runs [then] (with `$P`) only when it passes, else `STALE|NOHOOKS|NOPANE|DRAFT`.
     */
    fun idleOrLimitedThenCommand(tmux: String, claudeSessionId: String, then: String): String =
        build(tmux, ServerExpectation.IdleOrLimited(claudeSessionId), "", approve = false, emptyInput = true, checkOnly = true, onIdle = then)

    /** [idleCheckCommand]'s output: null = idle with an empty input, else why not. */
    fun idleCheckResult(output: String?): RefuseReason? {
        val token = output?.lineSequence()?.map { it.trim() }?.lastOrNull { it.startsWith("$SERVER_TOKEN ") }
            ?.removePrefix("$SERVER_TOKEN ")?.substringBefore(' ')
        return when (token) {
            "IDLE" -> null
            "STALE" -> RefuseReason.PROMPT_CHANGED
            "NOHOOKS" -> RefuseReason.NO_HOOKS
            "DRAFT" -> RefuseReason.DRAFT_IN_INPUT
            else -> RefuseReason.NOT_VERIFIABLE
        }
    }

    private fun build(
        tmux: String,
        expect: ServerExpectation,
        text: String,
        approve: Boolean,
        emptyInput: Boolean,
        checkOnly: Boolean,
        onIdle: String? = null,
        once: Once? = null,
    ): String {
        val decide = when (expect) {
            is ServerExpectation.Dialog -> {
                val want = sq("${expect.ev} ${expect.atMs}")
                "if [ -z \"\$L\" ]; then W=NOHOOKS; elif [ \"\$L\" = $want ]; then OK=1; else W=STALE; fi"
            }
            is ServerExpectation.Ready ->
                "case \"\$L\" in 'stop '*) OK=1;; '') " +
                    "if [ -n \"\$M\" ] && [ \"\$M\" -ge ${expect.stopEpochSec} ] 2>/dev/null; then OK=1; else W=STALE; fi;; " +
                    "*) W=STALE;; esac"
            // A `start` is a fresh, cleared or resumed session at its prompt (a drift relaunch too).
            ServerExpectation.Idle -> "case \"\$L\" in 'stop '*|'start '*) OK=1;; '') W=NOHOOKS;; *) W=STALE;; esac"
            is ServerExpectation.IdleOrLimited ->
                "case \"\$L\" in 'stop '*' $STOP_BG_B64') if lim; then OK=1; else W=STALE; fi;; " +
                    "'stop '*|'start '*) OK=1;; 'work '*) if lim; then OK=1; else W=STALE; fi;; '') W=NOHOOKS;; *) W=STALE;; esac"
            // After `end` the pane holds a shell: the text would run in bash.
            ServerExpectation.Working ->
                "case \"\$L\" in '') W=NOHOOKS;; 'perm '*|'ask '*|'end '*) W=STALE;; *) OK=1;; esac"
        }
        val name = sq(tmux)
        val send = if (approve) {
            // Claude 2.1.32x's Confirmation keys (verified live 2026-11-11 on a permission dialog): Enter = the focused
            // option, Escape = no. There is NO `y`/`n` binding: the old `n` + Enter was ignored and the Enter then
            // picked the focused "1. Yes" — the watch's and the Velín's "Ne" APPROVED the command. So: Escape for no,
            // and Enter for yes only while the focus sits on "1. Yes" of a permission dialog (never "Yes, and always
            // allow…" or "switch to auto mode", whatever the user moved the focus to on a terminal meanwhile).
            // Only the LAST `❯` of the screen is the focus (or, with no dialog, the input box): an older message of the
            // user's stands above it as `❯ 1. …` and must not pass for the dialog. The rule with the session's name, which may
            // hold a `❯` too, is neither.
            val focusLine = "$TMUX_CAPPED capture-pane -p -t \"\$P\" 2>/dev/null | LC_ALL=C awk '{ a[NR] = \$0; if (/[^ ]/) k = NR } " +
                "END { if (a[k] ~ /^( |─).* ─ *\$/) a[k] = \"\"; for (i = 1; i <= NR; i++) print a[i] }' | grep -a '❯' | tail -n 1"
            when (text) {
                // A dialog answered on a terminal meanwhile writes no event, so the hook check alone would let an
                // Escape interrupt the running turn: the screen must still show the dialog's numbered options.
                "n" -> "if ! $focusLine | grep -Eq '❯ *[0-9]+\\. '; " +
                    "then echo '$SERVER_TOKEN STALE'; " +
                    "elif $TMUX_CAPPED send-keys -t \"\$P\" Escape 2>/dev/null; " +
                    "then echo '$SERVER_TOKEN SENT'; else echo '$SERVER_TOKEN FAILED'; fi"
                "y" -> "\n" + yes(expect as? ServerExpectation.Dialog)
                else -> "echo '$SERVER_TOKEN FAILED'"
            }
        } else {
            "\n" + typed(sendableText(text), question = (expect as? ServerExpectation.Dialog)?.ev == "ask", timed = emptyInput, once = once)
        }
        fun refuse(token: String) = if (asksForClaim(once)) "no $token" else "echo '$SERVER_TOKEN $token'"
        // tac reads the file from its end: the pane's newest line is found without scanning
        // 20 MB of other panes' history.
        // Every tmux call is capped ([TMUX_CAPPED]): a hung tmux server would otherwise hold the
        // exec until its 8 s budget ran out, read as "may have been sent", and the ledger would
        // keep the prompt answered with nothing typed. A list-panes cut off (exit 124) leaves P
        // empty: NOPANE, nothing sent.
        // IdleOrLimited reads the event's extra too (`stop bg` = background tasks still run); every other expectation
        // compares exactly `<ev> <ms>`, as before.
        val evPrint = if (expect is ServerExpectation.IdleOrLimited) "\$2\" \"\$4\" \"\$6" else "\$2\" \"\$4"
        val limFn = (expect as? ServerExpectation.IdleOrLimited)?.let { limitedFunction(it.claudeSessionId) }.orEmpty()
        // `no` = a refusal, unless another device has taken the claim meanwhile
        val claimedFirst = if (once != null && asksForClaim(once)) "no() { if [ -d ${claim(once)} ]; then echo '$SERVER_TOKEN CLAIMED'; else echo \"$SERVER_TOKEN \$1\"; fi; }; " +
            "if [ -d ${claim(once)} ]; then echo '$SERVER_TOKEN CLAIMED'; else " else ""
        return limFn + claimedFirst + "N=\$(printf '%s' $name | base64 -w0); " +
            "E=\"\$HOME/${HookCommands.EVENTS_PATH.removePrefix("~/")}\"; OK=0; W=STALE; " +
            "rd() { L=''; SZ=\$(stat -c %s \"\$E\" 2>/dev/null || echo 0); " +
            "if [ ! -f \"\$HOME/${HookCommands.OFF_SWITCH_PATH.removePrefix("~/")}\" ] && " +
            "[ \"\$SZ\" -lt ${HookCommands.EVENTS_MAX_BYTES - 2048} ]; then " +
            "L=\$(tac \"\$E\" 2>/dev/null | awk -v n=\"\$N\" '\$1==\"claude-remote-ev\" && \$3==n {print $evPrint; exit}'); fi; }; " +
            "rd; L0=\$L; " +
            "M=\$(cat \"\$HOME/${MARKER_PATH.removePrefix("~/")}\" ${sq(LEGACY_MARKER_PATH)} 2>/dev/null | " +
            "awk -v n=$name '\$1==\"claude-remote-notify\" && \$2==n && \$3+0>m {m=\$3+0} END{if (m) print m}'); " +
            "$decide; " +
            "if [ \"\$OK\" = 1 ]; then " +
            "P=\$($TMUX_CAPPED list-panes -s -t ${sq("=$tmux:")} -F '#{pane_id}' 2>/dev/null | head -n 1); " +
            "if [ -z \"\$P\" ]; then ${refuse("NOPANE")}; " +
            (if (emptyInput) "elif D=\$($TMUX_CAPPED capture-pane -p -e -t \"\$P\" 2>/dev/null | $DRAFT_AWK); [ \"\$D\" != 0 ]; then " +
                (if (checkOnly) "echo '$SERVER_TOKEN DRAFT'; " else "if [ \"\$D\" = 1 ]; then ${refuse("DRAFT")}; else ${refuse("NOBOX")}; fi; ") else "") +
            (if (checkOnly) "else echo '$SERVER_TOKEN IDLE'; ${onIdle?.let { "$it; " }.orEmpty()}fi; " else "else echo '$SERVER_TOKEN SENDING'; $send; fi; ") +
            "else ${if (asksForClaim(once)) "no \"\$W\"" else "echo \"$SERVER_TOKEN \$W\""}; fi" + (if (claimedFirst.isEmpty()) "" else "; fi")
    }

    /**
     * The part of [serverCommand] that sends the "yes": Enter on the one-time `1. Yes` of a permission, or on the first option of a
     * question, focused as it opened. `§` stands for `$`. An answer in the terminal writes no event and Claude draws the next dialog
     * before its hook has run (measured: 30 ms later), so "the newest event is still mine" is no proof. Hence, in this order:
     *
     * - [otherDialog]: several dialogs wait (`QUEUED`);
     * - [proof]: the text of the event stands in the dialog, else `STALE` (another one) or `UNPROVEN` (nobody can tell);
     * - 0.3 s later the newest event and every row are still the same: two dialogs may say the same in their events (one description
     *   for two commands, two edits of a file), and the second one's hook has run by then;
     * - the last look and the Enter are ONE tmux call, as in `DialogScript.press`: the rows still stand where they stood, the pointer
     *   and the other options first of all, or no key goes (`STALE`).
     */
    private fun yes(dialog: ServerExpectation.Dialog?): String {
        // a permission: the one-time "1. Yes"; a question: its first option
        val question = dialog?.ev != "perm"
        return YES.trimIndent()
            .replace("@FOCUS@", if (question) "❯ *1\\. " else "❯ *1\\. Yes[[:space:]]*§")
            .replace("@OTHER@", otherDialog(question))
            .replace("@WANT@", sq("${dialog?.ev} ${dialog?.atMs}"))
            .replace("@PROOF@", (EAT + if (question) ASK_PROOF else PERM_PROOF).trimIndent().trim())
            .replace("@SAY@", "echo $SERVER_TOKEN")
            .replace("@TURN@", TURN_START)
            .replace("@STOP_BG@", STOP_BG_B64)
            .replace('§', '$')
    }

    private val YES = """
        t() { $TMUX_CAPPED "§@" 2>/dev/null; }
        # In a session with a name Claude draws a rule with it in the last row of the screen, under the dialog too: that one bounds nothing
        below() { LC_ALL=C awk '{ a[NR] = §0; if (/[^ ]/) k = NR } END { if (a[k] ~ /^( |─).* ─ *§/) a[k] = ""; for (i = 1; i <= NR; i++) print a[i] }'; }
        # R = the rows of the dialog: what stands below the last rule. G = tmux's own condition that they still stand there, whole and in their
        # places: the header and the options, then as many of the others as one call takes; empty when it would not notice a moved pointer.
        look() {
          C=§(t display-message -p -t "§P" '#{pane_in_mode} #{pane_width}' \; capture-pane -p -t "§P"); MD=§{C%%§'\n'*}; WD=§{MD#* }; MD=§{MD%% *}
          I=§(printf '%s\n' "§C" | below | LC_ALL=C awk '
            function row(i,  s) { s = l[i]
              gsub(/[\\^§.\[|()*+?{]/, "\\\\&", s); gsub(/#/, "##", s); gsub(/,/, "#,", s); gsub(/}/, "#}", s)
              return "#{==:#{C/r:^" s "§}," ln[i] "}" }
            function add(i,  s) { s = row(i); if (used[i]++ || len + length(s) > 12000) return; len += length(s) + 6; q[++nq] = s }
            function all(a, b,  m) { if (a >= b) return q[a]; m = int((a + b) / 2); return "#{&&:" all(a, m) "," all(m + 1, b) "}" }
            NR == 1 { next }
            { sub(/[ \t]+§/, ""); if (!(§0 in at)) at[§0] = NR - 1 }
            /^(────|▔▔▔▔)/ { n = 0; next }
            /[^ ]/ { ln[n] = NR - 1; l[n++] = §0 }
            END { i = 0; if (l[0] ~ /^  Planning: /) while (i < n && l[i] !~ /^  Ask/) i++
              for (j = i; j < n; j++) { print "R" l[j]; if (l[j] ~ /^ *❯ *1[.] /) o = j }
              # tmux tells only the first line a text stands in. A pointer that moves changes its own row and that of another option
              for (j = o; j < n; j++) if (l[j] ~ /^ *(❯ *)?[0-9]+[.] /) { if (at[l[j]] == ln[j]) add(j); else if (j == o) twin = 1; else miss = 1 }
              if (twin && miss) exit
              for (j = i; j < n; j++) if (at[l[j]] == ln[j]) add(j)
              print "G" all(1, nq) }')
          R=§(printf '%s\n' "§I" | sed -n 's/^R//p'); G=§(printf '%s\n' "§I" | sed -n 's/^G//p'); }
        # Has another edit of the turn a file of the same name? Then the path on the screen may be the end of that one: a path
        # always ends with the name, whatever folder it is shown from. The first text is the newest event's; one nobody can read
        # counts, and so does a log that no longer goes back to the beginning of the turn (it is cut to its last rows now and then).
        namesake() { B=; U=§(tac "§E" 2>/dev/null | awk -v n="§N" '§1=="claude-remote-ev" && §3==n {if (@TURN@) {z=1; exit}; if (§2=="perm" && !(§6 in u)) {u[§6]; print (§6=="" ? "-" : §6); if (++c>40) exit}} END {if (!z) print "-"}')
          [ "§(printf '%s\n' "§U" | wc -l)" -le 40 ] || return 0
          for u in §U; do
            if [ "§u" = - ] || [ §{#u} -ge 796 ]; then [ -n "§B" ]; return; fi
            u=§(printf '%s' "§u" | base64 -d 2>/dev/null); u="§{u%%: *}/§{u##*/}"
            if [ -z "§B" ]; then case "§u" in Edit/*|Write/*) B=§u;; *) return 1;; esac
            elif [ "§u" = "§B" ]; then return 0; fi
          done; return 1; }
        look; R0=§R
        if ! printf '%s\n' "§R" | grep -a '❯' | tail -n 1 | grep -Eq '@FOCUS@'; then @SAY@ STALE
        elif @OTHER@; then @SAY@ QUEUED
        else
          # what the user was shown = the text of that very event; the hook cuts it after 600 bytes
          X=§(tac "§E" 2>/dev/null | awk -v n="§N" -v w=@WANT@ '§1=="claude-remote-ev" && §3==n && §2" "§4==w {print §6; exit}')
          CUT=§{X%%=*}; [ §{#CUT} -ge 796 ] || CUT=
          X=§(printf '%s' "§X" | base64 -d 2>/dev/null)
          V=§(printf '%s\n' "§R" | X="§X" CUT="§CUT" LC_ALL=C awk '
            @PROOF@')
          { [ "§MD" = 0 ] && [ -n "§G" ]; } || [ "§V" != SAME ] || V=UNPROVEN
          if [ "§V" != SAME ]; then @SAY@ "§{V:-UNPROVEN}"
          else
            sleep 0.3; look; rd
            if [ "§L" != "§L0" ] || [ "§R" != "§R0" ] || [ "§MD" != 0 ] || [ -z "§G" ]; then @SAY@ STALE
            else
              A=§(t if-shell -F -t "§P" "#{&&:#{==:#{pane_in_mode},0},§G}" "send-keys -t §P Enter ; display-message -p 1" "display-message -p 0")
              # anything else = nobody knows whether it went: SENDING stays the last word
              case "§A" in 1) @SAY@ SENT;; 0) @SAY@ STALE;; esac
            fi
          fi
        fi
    """

    /**
     * The part of [serverCommand] that types a free text. `§` stands for `$`. The event log alone proves nothing: Claude draws a dialog
     * before its hook has written, and there a typed digit chose an option and any text with its Enter took the focused "1. Yes". Hence:
     *
     * - the text goes in as a bracketed paste, which answers no dialog of Claude's; `/`, `!` and `@` at its start work as when typed.
     *   Buffer, look and paste are ONE tmux call and the buffer never outlives it;
     * - the look ([guard]): the input box is on the screen, or, for a [question], the question. Five looks, one may fall into a redraw.
     *   None = `NOBOX`, nothing typed;
     * - Enter waits until the text is seen where it belongs (2 s): then the box has the keys, and a dialog that comes now is put aside
     *   until the text is sent. It goes in one tmux call with the same look, while the newest event is still the same;
     * - without the Enter it is `STALE_TYPED` only while the text is to be seen ([THERE_BOX], [THERE_ANSWER]). A Claude held up around the paste may
     *   draw a question first, which swallows the text: then `SENDING` stays the last word, nobody may say that it stands there.
     *
     * "Seen" is also what a Claude that is held up needs: an Enter it reads together with the text becomes a part of it. Measured with
     * 2.1.358 held for 0.15-1 s: no text stayed a draft, so a text said aloud has no pause of its own.
     *
     * A tmux call that gave no answer is never repeated. After the paste: with the buffer still there to be deleted it was not pasted and
     * cannot be any more (`FAILED`); without it, and after the Enter, tmux may still carry it out: `SENDING` stays the last word.
     *
     * [once]: its claim is a directory, `mkdir` makes it for one of those who ask, right before the first call that may paste, never for a
     * refusal before that. Who made it takes it back (`rmdir`) when it is certain that nothing was pasted; from then on it stays, also when the
     * script is cut off. Who comes in between hears `CLAIMED`: too careful, never a second text. A refusal asks for the claim once more, after
     * its own is given back, so one that is there is another device's. With `again` the claim may be somebody
     * else's: an own directory inside keeps it from being taken back under this text.
     *
     * [timed]: `SENT` carries the server's ms right before Enter, so the app reads only a Stop after it as the answer.
     */
    private fun typed(text: String, question: Boolean, timed: Boolean, once: Once?): String {
        if (text.isBlank()) return "echo '$SERVER_TOKEN FAILED'"
        return TEXT.trimIndent()
            .replace("@SPOT@", if (question) QUESTION_SPOT else BOX_SPOT)
            .replace("@QUEUED@", if (question) "$SEEN[ \"§1\" -gt 1 ]" else "false")
            .replace("@LOOK@", guard(question, enter = false)).replace("@LOOK_ENTER@", guard(question, enter = true))
            .replace("@CLAIM@", if (once == null) "" else CLAIM.replace("@DIR@", claim(once)).replace("@OR_INSIDE@", if (once.again) CLAIM_INSIDE else ""))
            .replace("@NO_CLAIM@", if (once == null) "" else "; CL=")
            .replace("@TAKEN@", if (once == null) "" else "\n  C) if [ -d \"§CL\" ]; then @SAY@ CLAIMED; else @SAY@ NOCLAIM; fi;;")
            .replace("@UNCLAIM@", if (once == null) "" else "rmdir \"§CL\" 2>/dev/null; ")
            .replace("@REFUSE@", if (asksForClaim(once)) "no" else "echo $SERVER_TOKEN")
            .replace("@THERE@", if (question) THERE_ANSWER else THERE_BOX)
            .replace("@TIME@", if (timed) "T=§(date +%s%3N 2>/dev/null); " else "")
            .replace("@SENT@", if (timed) "SENT \"§T\"" else "SENT")
            .replace("@SAY@", "echo $SERVER_TOKEN")
            .replace("@TURN@", TURN_START)
            .replace("@STOP_BG@", STOP_BG_B64)
            .replace('§', '$')
            .replace("@TEXT@", sq(text)) // the last one: it may hold any of the above
    }

    private val TEXT = """
        t() { $TMUX_CAPPED "§@" 2>/dev/null; }
        # The rows the text goes into; empty when they are not on the screen
        spot() { t capture-pane -p -t "§P" | LC_ALL=C awk '@SPOT@'; }
        if @QUEUED@; then @REFUSE@ QUEUED
        else
          B=crr§§; A=0; n=0@NO_CLAIM@
          while [ "§A" = 0 ] && [ §((n += 1)) -le 5 ]; do
            [ §n = 1 ] || sleep 0.1
            X=§(spot); [ -n "§X" ] || continue@CLAIM@
            A=§(printf '%s' @TEXT@ | t load-buffer -b "§B" - \; if-shell -F -t "§P" '@LOOK@' "paste-buffer -p -r -d -b §B -t §P ; display-message -p 1" "delete-buffer -b §B ; display-message -p 0")
          done
          case "§A" in
          0) @UNCLAIM@@REFUSE@ NOBOX;;@TAKEN@
          1) n=0
            while sleep 0.1; Y=§(spot); [ -z "§Y" ] || [ "§Y" = "§X" ]; do [ §((n += 1)) -lt 20 ] || break; done
            A=0; [ §n -lt 20 ] && n=4 || n=9
            while [ "§A" = 0 ] && [ §((n += 1)) -le 9 ]; do
              rd; [ "§L" = "§L0" ] || break
              @TIME@A=§(t if-shell -F -t "§P" '@LOOK_ENTER@' "send-keys -t §P Enter ; display-message -p 1" "display-message -p 0")
              [ "§A" != 0 ] || sleep 0.1
            done
            # anything else = nobody knows whether it went, or where the text is: SENDING stays the last word
            case "§A" in 1) @SAY@ @SENT@;; 0) Y=§(spot); if [ "§Y" != "§X" ] && @THERE@; then @SAY@ STALE_TYPED; fi;; esac;;
          # a buffer that is still there was not pasted
          *) if t delete-buffer -b "§B"; then @UNCLAIM@@REFUSE@ FAILED; fi;;
          esac
        fi
    """

    /** In [TEXT]: `§CL` = what this script made and may take back, empty until then. */
    private const val CLAIM = "\n    if [ -z \"§CL\" ]; then CL=@DIR@; (umask 077; mkdir -p \"§{CL%/*}\") 2>/dev/null; mkdir \"§CL\" 2>/dev/null@OR_INSIDE@ || { A=C; break; }; fi"

    private const val CLAIM_INSIDE = " || { CL=§CL/§§; mkdir -p \"§CL\" 2>/dev/null; }"

    /** A message row of the input box, `!` in shell mode, or the upper rule of a box taller than the pane lets it be: its first row
     *  is not shown, and in a narrow pane the name of the session stands right behind `more`. */
    private const val BOX_ROW = "^((❯|!)\u00a0|─.* ↑ [0-9]+ more )"

    /** The pointer on an option of any dialog. */
    private const val POINTER_ROW = "^ +❯ *[0-9]+[.] "

    /** awk: the last input box down to the rule under it. */
    private const val BOX_SPOT = "/$BOX_ROW/ {on = 1; s = §0; next} on && /^─/ {on = 0; r = s \"|\"} on {s = s \"\\n\" §0} END {print on ? s : r}"

    /** awk: from the pointer of a question on; only a question has it in the third column. */
    private const val QUESTION_SPOT = "/^  ❯ / {on = 1; s = \"\"} on {s = s \"\\n\" §0} END {print s}"

    /** Shell, in [TEXT]: the text stands in the box (`§Y` = what is seen of it now, already another one than before the paste). */
    private const val THERE_BOX = "[ -n \"§Y\" ]"

    /**
     * The same for a question: its own answer has the focus, which the footer says (`enter to submit`, with check boxes `enter to confirm`; on an
     * option it is `select`). A long answer in a low pane has pushed the pointer out: then ` ↑ 9 more lines` stands above the footer.
     */
    private const val THERE_ANSWER = "t capture-pane -p -t \"§P\" | LC_ALL=C awk '/^  ❯ |^ ↑ [0-9]+ more line/ {on = 1} on && /^  (.* )?enter to (submit|confirm)/ {r = 1} END {exit !r}'"

    /**
     * tmux's condition for a paste, and for its [enter]. The box: it stands on the screen and no dialog's pointer below it; one above it
     * is text of the conversation. A [question]: its header, or the row that says the pane is too low for its top, and its pointer
     * in the third column, which a pasted text moves to the own answer, never the first option; a new question opens on the first one.
     */
    private fun guard(question: Boolean, enter: Boolean): String {
        fun row(r: String) = "#{C/r:$r}"
        val header = "#{||:${row("^  Ask( ·|  )")},${row("^ ↑ [0-9]+ more line")}}"
        val seen = when {
            !question -> "#{&&:${row(BOX_ROW)},#{||:#{==:${row(POINTER_ROW)},0},#{e|<:${row(POINTER_ROW)},${row(BOX_ROW)}}}}"
            !enter -> "#{&&:$header,${row("^  ❯ ")}}"
            else -> "#{&&:$header,#{&&:${row("^  ❯ ")},#{==:${row("^  ❯ 1[.]")},0}}}"
        }
        return "#{&&:#{==:#{pane_in_mode},0},$seen}"
    }

    /**
     * Shell, since the last finished turn (background agents ask after `stop bg` too): `§1` = the open asks, `§2` = the perm/ask events that
     * say what the newest says.
     */
    private const val SEEN = "set -- §(tac \"§E\" 2>/dev/null | awk -v n=\"§N\" '§1==\"claude-remote-ev\" && §3==n " +
        "{if (@TURN@) exit; e=§2; " +
        "if (e==\"perm\" || e==\"ask\") {if (!c++) x=§6; if (§6==x) s++} else d=1; if (e==\"ask\" && !d) a++} END {print a+0, s+0}'); "

    /**
     * Shell condition: may the dialog on the screen (`§R`) be another one than the newest event names? Tools of one turn ask at
     * once (two reads, a fetch and a question, two agents): their hooks fire together, in any order, before the first dialog is
     * answered, and an answered permission writes no event, so the log alone cannot tell this from dialogs in a row. The screen
     * does (2.1.358): waiting permissions carry `1 of 2` at the end of the header, a question starts with `  Ask`. A question's
     * answer does write `askdone`, so two `ask` without it are both open. In a narrow pane the header of an agent has no room for
     * the count: only then another event of the turn must not say the same, nor be an edit of a file of the same name, whose path
     * the screen may show as well (`namesake`; it may be an answered one: refused all the same).
     * [question] = the newest event is an `ask`.
     */
    private fun otherDialog(question: Boolean): String {
        val head = "H=§(printf '%s\\n' \"§R\" | head -n 1); "
        // the count takes 8 columns more than the header (`10 of 12`: two more); a header that wrapped does not end with `agent`; Chinese and
        // the like (from U+3000 on, and the emoji) take two columns
        val noRoom = "printf '%s\\n' \"§H\" | LC_ALL=C awk -v w=\"§WD\" '/ · from / {s = §0; z = gsub(/[\\343-\\355\\357-\\364]/, \"&\", s); gsub(/[\\200-\\277]/, \"\", s); f = s !~ / agent§/ || length(s) + z + 11 > w} END {exit !f}'"
        val other = if (question) "[ \"§1\" -gt 1 ] || ! printf '%s\\n' \"§H\" | grep -Eq '^  Ask( ·|  )'"
        else "printf '%s\\n' \"§H\" | grep -Eq '^  Ask( ·|  )| [0-9]+ of [0-9]+ *§' || { $noRoom && { [ \"§2\" -gt 1 ] || namesake; }; }"
        return "{ $SEEN$head$other; }"
    }

    /**
     * awk: is the dialog on its input the one whose hook event wrote `§X` (`Bash: <description or command>`, `Write: <path>`,
     * `<question> [<option>, …]`)? Prints `SAME`, `STALE` for another text, `UNPROVEN` when the event says too little (a fetch, a
     * search, a skill, an MCP tool: only the tool's name; a text the hook cut, `§CUT`) or the dialog is cut off at the top. The whole
     * text has to agree, rows joined again: a row ends where the text goes on, or where it has blanks. Of a question it is the question and
     * its first option, the one Enter takes. Claude draws tabs as blanks, so in a text with a tab any run of blanks is one.
     */
    private val EAT = """
        function eat(s, r) { sub(/^ +(│ ?)?/, "", r); if (r == "") return s; if (tabs) gsub(/ +/, " ", r)
          if (index(s, r) != 1) { sub(/^[ \t\n]+/, "", s); sub(/^ +/, "", r); if (index(s, r) != 1) return "\001" }
          return substr(s, length(r) + 1) }
        BEGIN { x = ENVIRON["X"]; tabs = gsub(/\t/, " ", x); if (tabs) gsub(/ +/, " ", x) }
    """

    private val ASK_PROOF = """
        { l[n++] = §0; if (/^ *↑ [0-9]+ more line/) cut = 1; if (!o && /^ *❯ 1[.] /) o = n - 1 }
        END { v = cut || x == "" || ENVIRON["CUT"] ? "UNPROVEN" : "STALE"; y = l[o]; sub(/^ *❯ 1[.] /, "", y)
          if (!cut && o > 1) while (x != "") {
            s = x; for (i = 1; i < o; i++) s = eat(s, l[i]); s = eat(s, " [" y)
            for (i = o + 1; i < n && s != "\001" && s !~ /^(, |\])/; i++) s = eat(s, l[i])
            if (s ~ /^(, |\])/) { v = "SAME"; break }
            k = index(x, "] | "); x = k ? substr(x, k + 4) : "" }
          print v }
    """

    private val PERM_PROOF = """
        function is(s, a, b) { if (a >= b) return 0; for (; a < b; a++) s = eat(s, l[a]); return s ~ /^[ \t\n]*§/ }
        # Claude shows a path from the folder it stands in, which `cd` moved and nobody else knows: past its `../` it must be the end of the event`s path
        function path(p, a, b,  s, o, i, k) { for (i = a; i < b; i++) s = s l[i]; gsub(/ /, "", s); while (index(s, "../") == 1) { s = substr(s, 4); o = o "../" }
          for (;;) { if (is(o p, a, b)) return 1; if (!(k = index(p, "/"))) return 0; p = substr(p, k + 1) } }
        { l[n++] = §0; if (/^ *↑ [0-9]+ more line/) cut = 1; if (/^ *╌╌╌╌/) { if (!f) f = n - 1; g = n - 1 } }
        END { k = index(x, ": "); t = substr(x, 1, k - 1); x = substr(x, k + 2); h = l[0]; i = 1
          if (cut || ENVIRON["CUT"] || g <= f || t !~ /^(Bash|Read|Edit|Write)§/) { print "UNPROVEN"; exit }
          if (h ~ / · from /) while (i < f && l[i] !~ /│/ && l[i] ~ /  +[^ ]/) i++
          if (t == "Bash" && h ~ /^ Bash /) ok = is(x, i, f) || is("Run shell command", i, f) && is(x, f + 1, g)
          if (t == "Read" && h ~ /^ Read /) { sub(/ · lines [0-9-]+\)§/, ")", l[g-1]); ok = is("Read(" x ")", f + 1, g) }
          if (t == "Edit" && h ~ /^ Edit / || t == "Write" && h ~ /^ (Create|Overwrite) /) ok = path(x, i, f)
          print ok ? "SAME" : "STALE" }
    """

    /**
     * Whether a notification of [prompt] may offer "Ano": [text] = what its hook event says ([PromptTokens.Current.text]). For a tool whose
     * event names nothing the dialog could be told by (a fetch, a search, a skill, an MCP tool), or whose text the hook cut, [proof]
     * never passes; the user would only learn it after the tap. "Ne" always works.
     */
    fun offersYes(prompt: PromptFingerprint?, text: String?): Boolean {
        if (prompt?.kind != PromptKind.PERMISSION || text == null) return true
        return text.substringBefore(": ", "") in PROVABLE && text.substringAfter(": ").isNotBlank() && text.encodeToByteArray().size < 597
    }

    private val PROVABLE = setOf("Bash", "Read", "Edit", "Write")

    /**
     * awk: the event before which the turn on the screen began; background agents ask after `stop bg` too. Of the starts only that of a new
     * process (`source=startup`, as base64): one agent that compacts its context writes `source=compact` while another one waits.
     */
    private const val TURN_START = "(§2==\"start\" && index(§6,\"c291cmNlPXN0YXJ0\")==1) || §2==\"end\" || (§2==\"stop\" && §6!=\"@STOP_BG@\")"

    /** `stop`'s extra `bg` (background tasks still run) as the hook writes it: base64 of the two bytes. */
    private val STOP_BG_B64 = java.util.Base64.getEncoder().encodeToString("bg".toByteArray())

    /**
     * F5f (dodatek B4): shell function `lim` — true when the last ~64 KB of the transcript of [claudeSessionId]
     * (`<uuid>.jsonl` under any project dir of the shared `~/.claude/projects` and of every account's own) end at an assistant record that
     * carries `"isApiErrorMessage":true` and `"error":"rate_limit"`, with no user or assistant record after it, AND that
     * record's `timestamp` is later than the session's newest `work` hook event (dodatek A3: a limit before the last
     * prompt is an old one — the session works again; with no `work` in the events file, the newest event `$L`).
     * A JSON string holding those words has its quotes escaped (`\"type\"`), so only a record's own key matches. No
     * transcript, an unreadable one, a record without a readable time or a uuid of another charset = false (not
     * limited: the session is refused). Uses ReplyGuard's `$E`, `$N` and `$L`.
     */
    internal fun limitedFunction(claudeSessionId: String): String {
        val id = claudeSessionId.filter { it.isLetterOrDigit() || it == '-' }
        if (id.isEmpty()) return "lim() { false; }; "
        return "lim() { T=; for f in \"\$HOME\"/.claude/projects/*/$id.jsonl \"\$HOME\"/.claude-remote/accounts/*/projects/*/$id.jsonl; do " +
            "if [ -f \"\$f\" ]; then T=\$f; break; fi; done; [ -n \"\$T\" ] || return 1; " +
            "LR=\$(tail -c 65536 \"\$T\" 2>/dev/null | LC_ALL=C awk -v a='\"type\":\"assistant\"' -v u='\"type\":\"user\"' " +
            "-v e='\"isApiErrorMessage\":true' -v r='\"error\":\"rate_limit\"' " +
            "'index(\$0, a) { lim = (index(\$0, e) && index(\$0, r)) ? 1 : 0; ts = \"\"; " +
            "if (lim && match(\$0, /\"timestamp\":\"[0-9T:.Z+-]+\"/)) ts = substr(\$0, RSTART + 13, RLENGTH - 14); next } " +
            "index(\$0, u) { lim = 0 } END { print (lim + 0) \" \" ts }'); " +
            "[ \"\${LR%% *}\" = 1 ] && [ -n \"\${LR#* }\" ] || return 1; " +
            "LT=\$(date -d \"\${LR#* }\" +%s%3N 2>/dev/null) || return 1; " +
            "LW=\$(tac \"\$E\" 2>/dev/null | awk -v n=\"\$N\" '\$1==\"claude-remote-ev\" && \$3==n && \$2==\"work\" {print \$4; exit}'); " +
            "[ -n \"\$LW\" ] || LW=\$(printf '%s' \"\$L\" | awk '{print \$2}'); " +
            "[ -n \"\$LT\" ] && [ -n \"\$LW\" ] && [ \"\$LT\" -gt \"\$LW\" ] 2>/dev/null; }; "
    }

    /** Prints `0` for an empty input box, `1` for a draft, `-` when no box is on the screen ([InputBoxAwk]). */
    private val DRAFT_AWK = InputBoxAwk.command()

    /**
     * Reads the screen and sends no key: is Claude's input box on it? While a dialog waits, the box is gone. A dialog refused
     * or answered on another terminal leaves no hook event, so a pending approval has to be asked about here.
     */
    fun inputBoxCommand(tmux: String): String =
        "P=\$($TMUX_CAPPED list-panes -s -t ${sq("=$tmux:")} -F '#{pane_id}' 2>/dev/null | head -n 1); " +
            "D=; [ -n \"\$P\" ] && D=\$($TMUX_CAPPED capture-pane -p -e -t \"\$P\" 2>/dev/null | $DRAFT_AWK); " +
            "case \"\$D\" in 0|1) echo '$SERVER_TOKEN BOX';; *) echo '$SERVER_TOKEN NOBOX';; esac"

    /** [inputBoxCommand]'s output; anything unreadable = no box. */
    fun inputBoxShown(output: String?): Boolean = output?.lineSequence()?.any { it.trim() == "$SERVER_TOKEN BOX" } == true

    /** The server's ms of `CR_REPLY SENT <ms>` (emptyInput), null when it did not say (or not in ms). */
    fun sentAtServerMs(output: String?): Long? =
        output?.lineSequence()?.map { it.trim() }?.lastOrNull { it.startsWith("$SERVER_TOKEN SENT") }
            ?.removePrefix("$SERVER_TOKEN SENT")?.trim()?.takeIf { it.length >= 12 }?.toLongOrNull()

    /**
     * The refusal a watch reply earns before any state is looked at: an old watch build sends
     * no prompt identity at all (it shows "sent" for it, so the phone has to say so), and an
     * identity that does not decode names nothing.
     */
    fun watchRefusal(rawPrompt: String?): RefuseReason? = when {
        rawPrompt == null -> RefuseReason.WATCH_OUTDATED
        PromptFingerprint.decode(rawPrompt) == null -> RefuseReason.NO_PROMPT
        else -> null
    }

    /**
     * [serverResult] of a command that went on stdin ([StdinScript]): without its end marker it is never a success. A stdin that did not
     * arrive whole ran nothing; anything else cut short may have sent the key, and is not tried again.
     */
    internal fun stdinResult(stdout: String): RefuseReason? = when (val done = StdinScript.parse(stdout)) {
        is StdinScript.Outcome.Completed -> serverResult(done.out)
        StdinScript.Outcome.Incomplete -> when {
            StdinScript.TRUNCATED in stdout -> RefuseReason.NOT_VERIFIABLE
            SERVER_TOKEN in stdout -> serverResult(stdout) ?: RefuseReason.MAYBE_SENT
            else -> RefuseReason.MAYBE_SENT
        }
    }

    /**
     * null = sent; otherwise why not. Anything unexpected (no output, a failed exec) fails
     * closed; output that stops after SENDING (the exec broke off mid-way) may have been sent.
     */
    fun serverResult(output: String?): RefuseReason? {
        val token = output?.lineSequence()?.map { it.trim() }?.lastOrNull { it.startsWith("$SERVER_TOKEN ") }
            ?.removePrefix("$SERVER_TOKEN ")?.substringBefore(' ')
        return when (token) {
            "SENT" -> null
            "SENDING" -> RefuseReason.MAYBE_SENT
            "STALE" -> RefuseReason.PROMPT_CHANGED
            "STALE_TYPED" -> RefuseReason.TYPED_NOT_SENT
            "NOBOX" -> RefuseReason.NO_INPUT_BOX
            "QUEUED" -> RefuseReason.SEVERAL_DIALOGS
            // the event names too little to tell this dialog from another one
            "UNPROVEN" -> RefuseReason.NOT_VERIFIABLE
            "NOHOOKS" -> RefuseReason.NO_HOOKS
            "DRAFT" -> RefuseReason.DRAFT_IN_INPUT
            // this message was typed before, from here or from another device
            "CLAIMED" -> RefuseReason.ALREADY_ANSWERED
            else -> RefuseReason.NOT_VERIFIABLE
        }
    }
}

/**
 * The newest prompt each session announced. Set by every prompt event (also one that raised no
 * alert: the active tab in the foreground, an old replayed `perm`), cleared as soon as the
 * session leaves the prompt states — after WORKING, an APPROVAL with no new event must not
 * revive the key of the dialog that was answered.
 *
 * One dialog can be announced by two sources (hook event and screen detection, see
 * [PromptDialogDedup]); the key of the one held back as "the same dialog" is kept as an alias,
 * so the alert raised by the other one stays answerable.
 */
internal class PromptTokens(private val clock: () -> Long = { System.currentTimeMillis() }) {
    /**
     * [text]: what the prompt asks, as its hook event put it (`perm`: "Tool: description or
     * command", `ask`: "question [option, …]"), null for a prompt only the screen or a Stop marker
     * named. Shown by the Velín inbox; never part of the identity a reply is checked against.
     */
    data class Current(val prompt: PromptFingerprint, val aliases: Set<String> = emptySet(), val text: String? = null) {
        fun names(key: String) = key == prompt.key || key in aliases

        /** The hook event among the names ((ev, atMs)), the primary first. */
        fun hookEvent(): Pair<String, Long>? =
            NotifyKeys.hookEvent(prompt.key) ?: aliases.firstNotNullOfOrNull { NotifyKeys.hookEvent(it) }
    }

    internal class Entry(val current: Current, val atMs: Long, val replaced: Entry?)

    private val lock = Any()
    private val tokens = HashMap<String, Entry>()

    /** A session's newest prompt and when it appeared (device clock), for a view that lists them. */
    data class Shown(val current: Current, val atMs: Long)

    private val _shown = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Shown>>(emptyMap())

    /**
     * The same state as [current], published so a list of open prompts (the Velín inbox) redraws
     * when one appears, merges or goes away. Written under [lock] after every change.
     */
    val shown: kotlinx.coroutines.flow.StateFlow<Map<String, Shown>> = _shown

    private fun publish() {
        _shown.value = tokens.mapValues { (_, e) -> Shown(e.current, e.atMs) }
    }

    /** [atMs]: when the prompt appeared, on the device clock (a hook event's time corrected for skew). */
    fun note(sessionId: String, prompt: PromptFingerprint, atMs: Long = clock(), text: String? = null) = synchronized(lock) {
        val prev = tokens[sessionId]
        if (prev?.current?.prompt == prompt) {
            // The same prompt noted again (the alert after the hook's own note): keep it, but a
            // text the first note lacked is still worth having.
            if (text != null && prev.current.text == null) {
                tokens[sessionId] = Entry(prev.current.copy(text = text), prev.atMs, prev.replaced)
                publish()
            }
            return@synchronized
        }
        tokens[sessionId] = Entry(Current(prompt, text = text), atMs, prev?.let { Entry(it.current, it.atMs, null) })
        publish()
    }

    /**
     * The dedup held back the event [key] as the same dialog an alert already announced.
     * - Hook first: the screen's [key] joins the hook's prompt.
     * - Screen first: the hook was noted on arrival and replaced the screen's prompt; that one
     *   comes back as an alias, but only when the hook fired no later than [SAME_DIALOG_SLACK_MS]
     *   after the screen saw a dialog. A hook that fired later belongs to a dialog that came after
     *   the screen's one — the 15 s dedup window alone cannot tell them apart.
     */
    fun sameDialog(sessionId: String, key: String) = synchronized(lock) {
        val e = tokens[sessionId] ?: return@synchronized
        if (!e.current.prompt.kind.let { it == PromptKind.PERMISSION || it == PromptKind.QUESTION }) return@synchronized
        val prev = e.replaced
        val merged = when {
            e.current.prompt.key != key -> e.current.copy(aliases = e.current.aliases + key)
            prev != null && prev.current.prompt.kind.let { it == PromptKind.PERMISSION || it == PromptKind.QUESTION } &&
                e.atMs <= prev.atMs + SAME_DIALOG_SLACK_MS ->
                e.current.copy(aliases = e.current.aliases + prev.current.prompt.key + prev.current.aliases)
            else -> return@synchronized
        }
        tokens[sessionId] = Entry(merged, e.atMs, e.replaced)
        publish()
    }

    /** All that is known of the session's prompt, for [putBack]. */
    internal fun entry(sessionId: String): Entry? = synchronized(lock) { tokens[sessionId] }

    internal fun putBack(sessionId: String, entry: Entry?) = synchronized(lock) {
        if (entry == null) tokens.remove(sessionId) else tokens[sessionId] = entry
        publish()
    }

    fun onActivity(sessionId: String, activity: SessionActivity) {
        if (activity == SessionActivity.WAITING_FOR_INPUT || activity == SessionActivity.APPROVAL_NEEDED) return
        synchronized(lock) { if (tokens.remove(sessionId) != null) publish() }
    }

    fun current(sessionId: String): Current? = synchronized(lock) { tokens[sessionId]?.current }

    fun forget(sessionId: String) { synchronized(lock) { if (tokens.remove(sessionId) != null) publish() } }

    companion object {
        /**
         * How much later than the screen's sighting a hook may have fired and still be the same
         * dialog. The hook fires before the dialog is drawn and the screen sees it only after it
         * went quiet, so the true order is always hook first; this only absorbs clock-skew error.
         */
        const val SAME_DIALOG_SLACK_MS = 1_000L
    }
}

/**
 * One answer per prompt from outside the app. The server cannot tell an answered permission
 * from an open one (approving writes no event), so a second "Ano" with the same identity — a
 * repeat after "Nepotvrzeno", or the phone and the watch at once — would pass its check and
 * land in whatever comes next. A prompt is taken before the exec and stays taken when the keys
 * went out (or may have); any other outcome releases it for another try.
 */
internal class ReplyLedger(private val capacity: Int = 256) {
    private val lock = Any()
    private val inFlight = HashSet<String>()
    private val answered = object : LinkedHashMap<String, Unit>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>): Boolean = size > capacity
    }

    /** false when [key] is being answered right now or already was. */
    fun begin(key: String): Boolean = synchronized(lock) {
        if (key in inFlight || answered.containsKey(key)) false else inFlight.add(key)
    }

    /**
     * [why]: the outcome of the send that [begin] allowed (null = sent). Text left typed in the
     * input stays taken too: another try would type it a second time.
     */
    fun finish(key: String, why: RefuseReason?) {
        synchronized(lock) {
            inFlight.remove(key)
            if (why == null || why == RefuseReason.MAYBE_SENT || why == RefuseReason.TYPED_NOT_SENT) answered[key] = Unit
        }
    }
}
