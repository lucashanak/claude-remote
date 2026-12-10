package com.clauderemote.session.service

/**
 * Claude Code 2.1.34x asks before it resumes a conversation that another login started ("This session belongs to
 * another account" — Exit Claude Code / Change login / ❯ Copy to <login> and continue). Every account switch resumes
 * the conversation under the new login, so after each one the pane waited on that dialog until someone pressed Enter
 * on a terminal (2026-12-09). The copy is a new conversation (`forkedFrom` the old one); the manifest follows its id.
 *
 * [confirmScript] runs on the server right after a switch the user or Jarvis ordered and presses Enter ONCE, only
 * while the screen shows that dialog, the focused option is "Copy to <the target login's own e-mail> … and continue"
 * and the dialog's "Logged in as" names the same e-mail. The e-mail comes from the target account's own
 * `.claude.json` (`oauthAccount.emailAddress`; the default login's is `~/.claude.json`); no e-mail = nothing sent.
 * Anything else on the screen (another login, the focus moved, another dialog) = nothing sent, the dialog stays for
 * the user. The check and the key are one shell run, a few ms apart.
 */
object OwnerDialog {
    const val TOKEN = "CR_OWNER"
    const val DIALOG_TITLE = "This session belongs to another account"

    enum class Result {
        /** Enter sent and the dialog went away. */
        CONFIRMED,
        /** Enter sent, the dialog was still on the screen 10 s later (a long copy, or another screen). */
        SENT,
        /** The dialog was there, but not with the focus on "Copy to <target> and continue": nothing sent. */
        MISMATCH,
        /** Claude reached its input box without the dialog (same login, older Claude Code): nothing to do. */
        NONE,
        /** Neither the dialog nor a steady input box within the deadline: nothing sent. */
        TIMEOUT,
        /** The target login's e-mail could not be read: nothing sent. */
        NOEMAIL,
        /** The session has no pane. */
        NOPANE,
        /** Enter could not be sent. */
        FAILED,
        /** No answer from the server (no route, cut off). */
        UNKNOWN,
    }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * The script (for [StdinScript.EXEC]); [accountSlug] null/blank/`default` = the default login. A look every 0.5 s
     * until [maxSec] seconds passed (a deadline, not a count: a loaded box must not run past the app's budget). NONE
     * once Claude's input box stood [boxSec] seconds with no dialog, but not before [minSec] seconds (claude may draw
     * the box before it asks).
     *
     * One look reads the whole screen (`capture-pane -J`; Claude wraps long lines itself, so the lines are trimmed
     * and joined with one blank before any phrase is compared) and prints `<dialog> <box> <ok>`:
     * - dialog: the title is on the screen;
     * - box: a row starts with `❯`+NBSP (Claude's input box: the dialog replaces it; a dialog quoted in the
     *   conversation above the box is no dialog);
     * - ok: the title, then "Logged in as <em>", then the copy option in that order, exactly one focus row (`❯` + an
     *   ASCII blank) whose text, joined with the rows it wrapped onto, is "Copy to <em> … and continue", and no box.
     * The e-mail is compared as a fixed string followed by a blank, so a.b@c.cz never passes for a.b@c.c.
     */
    fun confirmScript(tmux: String, accountSlug: String?, maxSec: Int = 30, boxSec: Int = 4, minSec: Int = 12): String {
        val slug = accountSlug?.takeUnless { it.isBlank() || it == com.clauderemote.model.ClaudeAccount.DEFAULT_SLUG }
        val cj = if (slug == null) "\"\$HOME/.claude.json\"" else "\"\$HOME/.claude-remote/accounts/\"${sq(slug)}\"/.claude.json\""
        val look = "LC_ALL=C awk -v em=\"\$EM\" -v title=${sq(DIALOG_TITLE)} '" +
            "function tr(x) { sub(/^[ \\t]+/, \"\", x); sub(/[ \\t]+\$/, \"\", x); return x } " +
            "{ raw[NR] = \$0; L[NR] = tr(\$0) } " +
            "END { box = 0; J = \"\"; nf = 0; fl = 0; " +
            "for (i = 1; i <= NR; i++) { if (index(raw[i], \"\\342\\235\\257\\302\\240\") == 1) box = 1; " +
            "if (L[i] != \"\") J = J \" \" L[i]; if (index(L[i], \"\\342\\235\\257 \") == 1) { nf++; fl = i } } " +
            "gsub(/[ \\t]+/, \" \", J); J = J \" \"; " +
            "pt = index(J, \" \" title \" \"); pl = index(J, \" Logged in as \" em \" \"); pc = index(J, \" Copy to \" em \" \"); " +
            "F = \"\"; if (nf == 1) { F = tr(substr(L[fl], 4)); " +
            "for (k = fl + 1; k <= NR && k <= fl + 3 && F !~ /and continue\$/; k++) { " +
            "if (L[k] == \"\" || index(L[k], \"\\342\\235\\257\") == 1) break; F = F \" \" L[k] } gsub(/[ \\t]+/, \" \", F) } " +
            "ok = (pt > 0 && pl > pt && pc > pl && !box && nf == 1 && index(F, \"Copy to \" em \" \") == 1 && F ~ /and continue\$/) ? 1 : 0; " +
            "print (pt > 0 ? 1 : 0) \" \" box \" \" ok }'"
        val lookNow = "timeout -k 1 2 tmux -u capture-pane -p -J -t \"\$P\" 2>/dev/null | $look"
        return "CJ=$cj; " +
            // the login's own address: the first emailAddress inside oauthAccount (the file is pretty-printed JSON)
            "EM=\$(sed -n '/\"oauthAccount\"/,/}/p' \"\$CJ\" 2>/dev/null | grep -o '\"emailAddress\": *\"[^\"]*\"' | head -n 1 | sed 's/.*: *\"\\([^\"]*\\)\"\$/\\1/'); " +
            "case \"\$EM\" in *@*) ;; *) echo '$TOKEN NOEMAIL'; exit 0;; esac; " +
            // the pane the restart typed into (respawn-pane -t '=name:')
            "P=\$(timeout -k 1 2 tmux -u display-message -p -t ${sq("=$tmux:")} '#{pane_id}' 2>/dev/null); " +
            "case \"\$P\" in %*) ;; *) echo '$TOKEN NOPANE'; exit 0;; esac; " +
            "T0=\$SECONDS; END=\$((SECONDS + $maxSec)); BS=-1; seen=0; " +
            "while [ \$SECONDS -lt \$END ]; do " +
            "R=\$($lookNow); " +
            "case \"\$R\" in " +
            "'1 0 1') " +
            "if timeout -k 1 2 tmux -u send-keys -t \"\$P\" Enter 2>/dev/null; then " +
            "E2=\$((SECONDS + 10)); while [ \$SECONDS -lt \$E2 ]; do sleep 0.5; " +
            // a capture that failed (empty) proves nothing: only a screen read without the title confirms
            "S=\$(timeout -k 1 2 tmux -u capture-pane -p -J -t \"\$P\" 2>/dev/null); [ -n \"\$S\" ] || continue; " +
            "case \"\$(printf '%s\\n' \"\$S\" | $look)\" in 1*) ;; *) echo '$TOKEN CONFIRMED'; exit 0;; esac; done; " +
            "echo '$TOKEN SENT'; else echo '$TOKEN FAILED'; fi; exit 0;; " +
            "1*) seen=1; BS=-1;; " +
            "'0 1 '*) [ \$BS -ge 0 ] || BS=\$SECONDS; " +
            "if [ \$((SECONDS - BS)) -ge $boxSec ] && [ \$((SECONDS - T0)) -ge $minSec ]; then echo '$TOKEN NONE'; exit 0; fi;; " +
            "*) BS=-1;; esac; sleep 0.5; done; " +
            "if [ \$seen = 1 ]; then echo '$TOKEN MISMATCH'; else echo '$TOKEN TIMEOUT'; fi"
    }

    fun parse(output: String?): Result {
        val word = output?.lineSequence()?.map { it.trim() }?.lastOrNull { it.startsWith("$TOKEN ") }
            ?.removePrefix("$TOKEN ")?.trim()
        return Result.entries.firstOrNull { it.name == word } ?: Result.UNKNOWN
    }
}
