package com.clauderemote.session.service

/**
 * Claude Code 2.1.34x asks before it resumes a conversation that another login started ("This session belongs to
 * another account" — Exit Claude Code / Change login / ❯ Copy to <login> and continue). Every account switch resumes
 * the conversation under the new login, so after each one the pane waited on that dialog until someone pressed Enter
 * on a terminal (2026-12-09). The copy is a new conversation (`forkedFrom` the old one); the manifest follows its id.
 *
 * Since 2.1.355 that dialog opens on "Exit Claude Code", and the copy asks once more ("Copy this session to <login>?",
 * opened on "Go Back") because the new login's organization gets to see the history; the app's own switch dialog says so.
 *
 * [confirmScript] runs on the server right after a switch the user or Jarvis ordered, moves the focus to the copy and
 * confirms both dialogs, every key only while the screen shows that dialog naming the target login's own e-mail. The
 * e-mail comes from the target account's own `.claude.json` (`oauthAccount.emailAddress`; the default login's is
 * `~/.claude.json`); no e-mail = nothing sent. Anything else on the screen = nothing sent, the dialog stays for the user.
 */
object OwnerDialog {
    const val TOKEN = "CR_OWNER"
    const val DIALOG_TITLE = "This session belongs to another account"
    /** The second dialog (2.1.355): "Copy this session to <login>?" — Continue / ❯ Go Back. */
    const val COPY_TITLE = "Copy this session to"

    enum class Result {
        /** Enter sent and the dialog went away. */
        CONFIRMED,
        /** Enter sent, the dialog was still on the screen 10 s later (a long copy, or another screen). */
        SENT,
        /** The dialog was there, but not for the target login, or the focus did not move: nothing confirmed. */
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
     * The script (for [StdinScript.EXEC]); [accountSlug] null/blank/`default` = the default login. A look every 0.4 s
     * until [maxSec] seconds passed (a deadline, not a count: a loaded box must not run past the app's budget), then
     * 10 s more after an Enter (12 s past [maxSec] at most). After the first Enter only a steady input box means that no
     * second dialog comes: a screen with neither may still be copying. NONE once Claude's input box stood [boxSec] seconds with no dialog, but not before
     * [minSec] seconds (claude may draw the box before it asks).
     *
     * One look reads the whole screen (`capture-pane -J`; Claude wraps long lines itself, so rows are trimmed and
     * joined with one blank before a phrase is compared) and prints one word. Only the rows from the LAST dialog title
     * down count: the conversation above it has `❯` rows of its own.
     * - `exit`, `login`, `copy`: the first dialog, by its focused option; `back`, `go`: the second one ("Go Back",
     *   "Continue"). Only when the dialog names the target login's e-mail, exactly one row has the focus (`❯` + blank)
     *   and no input box (`❯` + NBSP) stands below the title.
     * - `other`: a dialog's title without all of that; `box`: no dialog, Claude's input box (under its rule); `none`.
     *   A rule all covered by the session's name is told from text by its colour, so `none` is checked once more on a
     *   capture with the colours ([InputBoxAwk]).
     * The e-mail is compared as a fixed string with its end, so a.b@c.cz never passes for a.b@c.c.
     *
     * A key is sent only when the look differs from the one the last key was sent on, so a slow redraw never gets a
     * second key, and each dialog gets at most one Enter.
     */
    fun confirmScript(tmux: String, accountSlug: String?, maxSec: Int = 30, boxSec: Int = 4, minSec: Int = 12): String {
        val slug = accountSlug?.takeUnless { it.isBlank() || it == com.clauderemote.model.ClaudeAccount.DEFAULT_SLUG }
        val cj = if (slug == null) "\"\$HOME/.claude.json\"" else "\"\$HOME/.claude-remote/accounts/\"${sq(slug)}\"/.claude.json\""
        val look = """
            function tr(x) { gsub(/[ \t]+/, " ", x); sub(/^ /, "", x); sub(/ ${'$'}/, "", x); return x }
            function join(a, b,   k, s) { s = ""; for (k = a; k <= b && k <= NR; k++) if (L[k] != "") s = s " " L[k]; return s " " }
            { raw[NR] = ${'$'}0; L[NR] = tr(${'$'}0) }
            END {
              kind = 0
              for (i = NR; i >= 1 && !kind; i--) {
                if (L[i] == "") continue
                h = join(i, i + 5)
                if (index(h, " " title " ") == 1) { kind = 1; at = i }
                else if (index(h, " " title2 " ") == 1) { kind = 2; at = i }
              }
              if (!kind) {
                for (i = 2; i <= NR; i++) if (index(raw[i], "\342\235\257\302\240") == 1 && index(raw[i-1], "\342\224\200") == 1) { print "box"; exit }
                print "none"; exit
              }
              nf = 0
              for (i = at; i <= NR; i++) {
                if (index(raw[i], "\342\235\257\302\240") == 1) { print "other"; exit }
                if (index(L[i], "\342\235\257 ") == 1) { nf++; fl = i }
              }
              if (nf != 1) { print "other"; exit }
              J = join(at, NR); F = tr(substr(L[fl], 4))
              if (kind == 2) {
                named = (index(J, " " title2 " " em " ") == 1 || index(J, " " title2 " " em "? ") == 1)
                print (!named) ? "other" : (F == "Go Back") ? "back" : (F == "Continue") ? "go" : "other"; exit
              }
              pl = index(J, " Logged in as " em " "); pc = index(J, " Copy to " em " ")
              if (!(pl > 1 && pc > pl)) { print "other"; exit }
              if (F == "Exit Claude Code") { print "exit"; exit }
              if (F == "Change login") { print "login"; exit }
              for (k = fl + 1; k <= NR && k <= fl + 3 && F !~ /and continue${'$'}/; k++) { if (L[k] == "") break; F = F " " L[k] }
              print (index(F, "Copy to " em " ") == 1 && F ~ /and continue${'$'}/) ? "copy" : "other"
            }
        """.trimIndent()
        return """
            CJ=$cj
            EM=${'$'}(sed -n '/"oauthAccount"/,/}/p' "${'$'}CJ" 2>/dev/null | grep -o '"emailAddress": *"[^"]*"' | head -n 1 | sed 's/.*: *"\([^"]*\)"${'$'}/\1/')
            case "${'$'}EM" in *@*) ;; *) echo '$TOKEN NOEMAIL'; exit 0;; esac
            P=${'$'}(timeout -k 1 2 tmux -u display-message -p -t ${sq("=$tmux:")} '#{pane_id}' 2>/dev/null)
            case "${'$'}P" in %*) ;; *) echo '$TOKEN NOPANE'; exit 0;; esac
            LOOK=${sq(look)}
            T0=${'$'}SECONDS; END=${'$'}((SECONDS + $maxSec)); BS=-1; GS=-1; seen=0; LAST=; E1=0; E2=0
            while [ ${'$'}SECONDS -lt ${'$'}END ]; do
              S=${'$'}(timeout -k 1 2 tmux -u capture-pane -p -J -t "${'$'}P" 2>/dev/null)
              [ -n "${'$'}S" ] || { sleep 0.4; continue; }
              R=${'$'}(printf '%s\n' "${'$'}S" | LC_ALL=C awk -v em="${'$'}EM" -v title=${sq(DIALOG_TITLE)} -v title2=${sq(COPY_TITLE)} "${'$'}LOOK")
              if [ "${'$'}R" = none ]; then
                case "${'$'}(timeout -k 1 2 tmux -u capture-pane -p -e -t "${'$'}P" 2>/dev/null | ${InputBoxAwk.command()})" in 0|1) R=box;; esac
              fi
              K=
              case "${'$'}R" in
                exit|login) [ ${'$'}E1 = 1 ] || K=Down;;
                copy) [ ${'$'}E1 = 1 ] || K=Enter;;
                back) [ ${'$'}E2 = 1 ] || K=Up;;
                go) [ ${'$'}E2 = 1 ] || K=Enter;;
              esac
              case "${'$'}R" in
                box) [ ${'$'}BS -ge 0 ] || BS=${'$'}SECONDS;;
                none) BS=-1;;
                *) seen=1; BS=-1;;
              esac
              case "${'$'}R" in
                box) [ ${'$'}GS -ge 0 ] || GS=${'$'}SECONDS;;
                none) [ ${'$'}E2 = 1 ] || GS=-1; [ ${'$'}E2 = 0 ] || [ ${'$'}GS -ge 0 ] || GS=${'$'}SECONDS;;
                *) GS=-1;;
              esac
              if [ -n "${'$'}K" ] && [ "${'$'}R" != "${'$'}LAST" ]; then
                timeout -k 1 2 tmux -u send-keys -t "${'$'}P" "${'$'}K" 2>/dev/null || { echo '$TOKEN FAILED'; exit 0; }
                LAST=${'$'}R
                if [ ${'$'}K = Enter ]; then END=${'$'}((SECONDS + 10)); [ ${'$'}END -le ${'$'}((T0 + $maxSec + 12)) ] || END=${'$'}((T0 + $maxSec + 12)); if [ "${'$'}R" = go ]; then E1=1; E2=1; else E1=1; fi; fi
              elif [ ${'$'}E1 = 1 ] && [ ${'$'}GS -ge 0 ] && { [ ${'$'}E2 = 1 ] || [ ${'$'}((SECONDS - GS)) -ge 3 ]; }; then
                echo '$TOKEN CONFIRMED'; exit 0
              elif [ ${'$'}seen = 0 ] && [ ${'$'}BS -ge 0 ] && [ ${'$'}((SECONDS - BS)) -ge $boxSec ] && [ ${'$'}((SECONDS - T0)) -ge $minSec ]; then
                echo '$TOKEN NONE'; exit 0
              fi
              sleep 0.4
            done
            if [ ${'$'}E1 = 1 ]; then echo '$TOKEN SENT'; elif [ ${'$'}seen = 1 ]; then echo '$TOKEN MISMATCH'; else echo '$TOKEN TIMEOUT'; fi
        """.trimIndent()
    }

    fun parse(output: String?): Result {
        val word = output?.lineSequence()?.map { it.trim() }?.lastOrNull { it.startsWith("$TOKEN ") }
            ?.removePrefix("$TOKEN ")?.trim()
        return Result.entries.firstOrNull { it.name == word } ?: Result.UNKNOWN
    }
}
