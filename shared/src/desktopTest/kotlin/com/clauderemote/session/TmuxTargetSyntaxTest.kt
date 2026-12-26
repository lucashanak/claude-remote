package com.clauderemote.session

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-level guard against tmux PREFIX-MATCHING targets.
 *
 * tmux resolves `-t name` as exact → **prefix** → fnmatch, so an operation
 * aimed at session `x` silently hits `x-2` when `x` itself doesn't exist.
 * Measured on tmux 3.5a: `kill-session -t 'proj--cashy'` killed the session
 * named `proj--cashy-2`. In this app that means the user's WRONG Claude session
 * gets killed, renamed, scrolled or reported on. `=` forces an exact match.
 *
 * Why a source scan rather than ordinary unit tests: this defect has now been
 * found and fixed FIVE separate times across the codebase (has-session,
 * kill-session, rename-session ×2, copy-mode/send-keys, display-message). Most
 * of those command strings are built inline inside functions that need a live
 * SSH session, so they are not reachable from a unit test — and no test of the
 * existing strings can catch the NEXT one somebody writes. This scan can.
 *
 * Correct forms, all verified against real tmux 3.5a:
 *  - target-SESSION (`has-session`, `kill-session`, `rename-session`) → `-t '=name'`
 *  - target-WINDOW (`list-panes`, also with `-s`; `resize-window`, `kill-window`…) → `-t '=name:'`. `'=name'` without
 *    the colon is looked up as a window name first and then as a session by PREFIX, the `=` lost: with `x` gone,
 *    `list-panes -s -t '=x'` listed the panes of `x--y` (F5k).
 *  - target-PANE (`send-keys`, `respawn-pane`, `copy-mode`, `display-message`)
 *    → `-t '=name:'`. Note `'=name'` WITHOUT the trailing colon is rejected
 *    outright for a pane target ("can't find pane"), so the colon is required,
 *    not cosmetic.
 */
class TmuxTargetSyntaxTest {

    /** tmux subcommands whose `-t` resolves a session/window/pane by NAME. */
    private val nameTargetedVerbs = listOf(
        "has-session", "kill-session", "rename-session", "new-window",
        "send-keys", "respawn-pane", "copy-mode", "display-message",
        "list-panes", "attach-session", "list-clients", "resize-window",
    )

    /**
     * Lines that legitimately use a plain `-t`, with the reason. Matched as a
     * substring of the offending line. Keep this list SHORT and justified — it
     * is the only thing standing between this test and being switched off.
     */
    private val allowed = listOf(
        // Targets a client TTY / client name, not a session name — `=` is a
        // session-name qualifier and does not apply.
        "detach-client -t \\\"\\\$CRT\\\"",
        "refresh-client -t \\\"\\\$c\\\"",
        // Inside the embedded bash: `$s` is produced by `tmux list-sessions`
        // itself, so it is exact by construction.
        "list-panes -t \"\${'\$'}s\"",
        "display-message -p -t \"\${'\$'}s\"",
        // Literal internal keepalive name in the embedded installer. Changing
        // the script body would require a MARKER version bump, and the script's
        // own comments warn that the resulting reinstall correlates with the
        // tmux-server SIGSEGV. Not worth it for a theoretical `__anchor__*`
        // collision.
        "kill-session -t __anchor__",
        // hook-ev.sh: `§TMUX_PANE` is a pane ID (`%12`) that tmux itself put into the hook's
        // environment: unique and exact by construction, no name is looked up. (`§` stands
        // for `$` in the Kotlin raw string, see HookCommands.)
        "display-message -p -t \"§TMUX_PANE\"",
    )

    private fun kotlinSources(): List<File> =
        listOf("shared/src", "androidApp/src", "wearApp/src", "desktopApp/src")
            .map { File("../$it") }
            .filter { it.isDirectory }
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" } }
            // Test sources legitimately assert on both the correct and the old
            // buggy forms, so they must not be scanned.
            .filterNot { it.path.contains("Test/") || it.name.endsWith("Test.kt") }

    @Test
    fun everyTmuxNameTargetUsesExactMatchSyntax() {
        val sources = kotlinSources()
        // Guard the guard: if the path resolution breaks, an empty file list
        // would make this test pass vacuously forever.
        assertTrue(
            sources.size > 20,
            "expected to scan the Kotlin sources but found only ${sources.size} files — " +
                "the working-directory assumption in kotlinSources() is probably wrong, " +
                "which would make this test pass without checking anything"
        )

        val offenders = mutableListOf<String>()
        for (file in sources) {
            file.readLines().forEachIndexed { idx, line ->
                if (allowed.any { it in line }) return@forEachIndexed
                for (verb in nameTargetedVerbs) {
                    // Match `tmux <verb> ... -t <quote><something-not-=>`.
                    //
                    // Requiring WHITESPACE after `-t` is deliberate: tmux's own
                    // exact-match spelling `-t=name` (used by the embedded bash as
                    // `-t="$VAR"`) puts the `=` BEFORE the quote and is already
                    // correct. An earlier `-t[= ]+` here flagged all five of those
                    // as offenders — a false positive that would have driven someone
                    // to "fix" working code.
                    val re = Regex("""tmux\s+$verb\b[^\n]*?-t\s+(['"])(?!=)""")
                    if (re.containsMatchIn(line)) {
                        offenders += "${file.path}:${idx + 1}  [$verb]  ${line.trim().take(140)}"
                    }
                }
            }
        }

        assertTrue(
            offenders.isEmpty(),
            "tmux target(s) without the `=` exact-match prefix — these PREFIX-MATCH and can " +
                "hit the wrong session (verified on tmux 3.5a).\n" +
                "Use `-t '=name'` for session targets, `-t '=name:'` for pane targets " +
                "(send-keys / respawn-pane / copy-mode / display-message).\n" +
                "If a target genuinely isn't a session name (a client tty, for example), add it " +
                "to `allowed` in this test WITH a reason.\n\n" +
                offenders.joinToString("\n")
        )
    }

    @Test
    fun paneTargetedVerbsCarryTheTrailingColon() {
        // `-t '=name'` is silently WRONG for a pane target: tmux rejects it with
        // "can't find pane", so a restart/scroll would fail outright rather than
        // mis-target. Catch an over-eager "consistency" fix that strips the colon.
        val paneVerbs = listOf("send-keys", "respawn-pane", "copy-mode", "display-message")
        val offenders = mutableListOf<String>()
        for (file in kotlinSources()) {
            file.readLines().forEachIndexed { idx, line ->
                if (allowed.any { it in line }) return@forEachIndexed
                for (verb in paneVerbs) {
                    // An `=`-prefixed pane target that ends the quote with no `:`
                    // before it. Skip lines interpolating a pre-built target var.
                    val re = Regex("""tmux\s+$verb\b[^\n]*?-t\s+(['"])=[^'":]*\1""")
                    if (re.containsMatchIn(line)) {
                        offenders += "${file.path}:${idx + 1}  [$verb]  ${line.trim().take(140)}"
                    }
                }
            }
        }
        assertTrue(
            offenders.isEmpty(),
            "pane-targeted tmux verb using `=name` without the required trailing `:` — " +
                "tmux rejects this with \"can't find pane\" (verified on 3.5a):\n" +
                offenders.joinToString("\n")
        )
    }

    @Test
    fun windowScopedSetOptionCarriesTheTrailingColon() {
        // `set-option -w` (and `set-window-option`) target a WINDOW, which —
        // like a pane target — needs the trailing colon: `-t '=name'` without
        // it is REJECTED outright ("no such window", verified live on tmux
        // 3.5a). Unlike the pane-target case above, this one fails SILENTLY
        // when chained with `2>/dev/null`: buildAttachCommand's window-size
        // un-pin shipped for a while as exactly this — a no-op that looked
        // fine because the error was swallowed.
        //
        // Deliberately NOT flagged (these are correct as-is):
        //  - plain `set-option -t '=name'` (no `-w`/`-p`) is a SESSION target,
        //    which correctly has NO colon.
        //  - `set-option -g`/`-s` (global/server scope) take no `-t` at all.
        val offenders = mutableListOf<String>()
        for (file in kotlinSources()) {
            file.readLines().forEachIndexed { idx, line ->
                if (allowed.any { it in line }) return@forEachIndexed
                val isSetWindowOption = Regex("""tmux\s+set-window-option\b""").containsMatchIn(line)
                val isWindowScopedSetOption = isSetWindowOption ||
                    (Regex("""tmux\s+set-option\b""").containsMatchIn(line) &&
                        Regex("""(?<=\s)-w(?=\s)""").containsMatchIn(line))
                if (!isWindowScopedSetOption) return@forEachIndexed
                // Same no-colon-before-closing-quote check as the pane-target
                // test above: a `-t` target of the form `'=something'` with no
                // `:` anywhere before the closing quote.
                val noColonTarget = Regex("""-t\s+(['"])=[^'":]*\1""")
                if (noColonTarget.containsMatchIn(line)) {
                    offenders += "${file.path}:${idx + 1}  [window set-option]  ${line.trim().take(140)}"
                }
            }
        }
        assertTrue(
            offenders.isEmpty(),
            "window-scoped tmux set-option using `=name` without the required trailing `:` — " +
                "tmux rejects this with \"no such window\" (verified on 3.5a), and a trailing " +
                "`2>/dev/null` swallows that failure silently:\n" +
                offenders.joinToString("\n")
        )
    }

    /**
     * Kolo 2 (review C1-1, HIGH): the forms the scans above do not see — a tmux run through a shell variable
     * (`$t display-message …`, `$CR_T tmux …`) and a target that is a pre-built Kotlin variable (`-t $target`). For a
     * PANE verb the variable must be built with the trailing `:`: the cleanup's `display-message -t $target` (`'=name'`)
     * answered nothing on tmux 3.5a, so the cleanup never killed its session.
     */
    @Test
    fun paneVerbsWithAPrebuiltTargetVariableBuildItWithTheColon() {
        val paneVerbs = listOf("send-keys", "respawn-pane", "copy-mode", "display-message")
        val offenders = mutableListOf<String>()
        var checked = 0
        for (file in kotlinSources()) {
            val text = file.readText()
            file.readLines().forEachIndexed { idx, line ->
                if (allowed.any { it in line }) return@forEachIndexed
                for (verb in paneVerbs) {
                    val m = Regex("""(?:tmux|\$\w+|\$\{\w+\})\s+$verb\b[^\n]*?-t\s+\$\{?(\w+)""").find(line) ?: continue
                    val name = m.groupValues[1]
                    if (name == "c" || name.startsWith("CR_")) continue   // shell variables, not Kotlin targets
                    checked++
                    val def = Regex("""val\s+$name\s*=\s*([^\n]*)""").find(text)?.groupValues?.get(1)
                    if (def == null || "\":" !in def) {   // a string literal starting with ':' (`":"`, `":'"`) ends the target
                        offenders += "${file.path}:${idx + 1}  [$verb -t \$$name]  defined as: ${def ?: "(not found)"}"
                    }
                }
            }
        }
        assertTrue(checked > 0, "the scan must see the pre-built pane targets (the cleanup's, the restart's)")
        assertTrue(offenders.isEmpty(), "pane verb with a pre-built target lacking the trailing `:`:\n" + offenders.joinToString("\n"))
    }

    /** Kolo 2: a session verb run through a shell variable (`$t kill-session -t '…'`) is held to the same `=` rule. */
    @Test
    fun tmuxRunThroughAShellVariableStillUsesExactTargets() {
        val offenders = mutableListOf<String>()
        for (file in kotlinSources()) {
            file.readLines().forEachIndexed { idx, line ->
                if (allowed.any { it in line }) return@forEachIndexed
                for (verb in nameTargetedVerbs) {
                    val re = Regex("""\$\{?\w+\}?\s+$verb\b[^\n]*?-t\s+(['"])(?!=)""")
                    if (re.containsMatchIn(line)) offenders += "${file.path}:${idx + 1}  [$verb]  ${line.trim().take(140)}"
                }
            }
        }
        assertTrue(offenders.isEmpty(), offenders.joinToString("\n"))
    }

    /** Verbs whose `-t` is a session: `=name` is exact there. */
    private val sessionVerbs = listOf(
        "has-session", "kill-session", "rename-session", "attach-session", "list-clients", "list-windows",
        "show-environment", "set-environment",
    )

    /** Verbs whose `-t` is a window or a pane: only `=name:` is exact (a window) or accepted at all (a pane). */
    private val windowOrPaneVerbs = listOf(
        "list-panes", "resize-window", "kill-window", "select-window", "rename-window", "respawn-window", "new-window",
        "split-window", "select-pane", "send-keys", "capture-pane", "paste-buffer", "copy-mode", "display-message",
        "respawn-pane", "kill-pane", "pipe-pane", "set-window-option",
    )

    /**
     * A pane id a script read from tmux itself (`"$P"`, `"$TMUX_PANE"`), in the ways a Kotlin string spells it. Without
     * quotes of its own (`"send-keys -t §P C-m"`) it stands inside a command DialogScript hands to `if-shell`.
     */
    private val paneId = Regex("""(\\?")?(\\?\$|\$\{'\$'}|§)(P|TMUX_PANE)(\\?"[\s\S]*)?""")

    /** The word after `-t` at [from]: up to a blank outside quotes and `${…}`. */
    private fun targetWord(s: String, from: Int): String {
        var i = from
        var depth = 0
        var quote: Char? = null
        while (i < s.length) {
            val c = s[i]
            when {
                s.startsWith("\${", i) -> { depth++; i++ }
                depth > 0 -> if (c == '{') depth++ else if (c == '}') depth--
                quote != null -> if (c == quote) quote = null
                c == '\'' || c == '"' -> quote = c
                c.isWhitespace() || c == ')' || c == ';' -> return s.substring(from, i)
            }
            i++
        }
        return s.substring(from)
    }

    /** Every `-t` target of [source] that is not exact for its verb, plus how many were checked. */
    private fun inexactTargets(source: String): Pair<List<String>, Int> {
        val code = source.lines().filterNot { l -> l.trim().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
            .joinToString("\n").replace(Regex("""(?<!\\)"\s*\+\s*\n\s*""""), "")
        val offenders = mutableListOf<String>()
        var checked = 0
        for (m in Regex("""(?<![\w-])(${(sessionVerbs + windowOrPaneVerbs).joinToString("|")})(?= )[^\n;|&]*? -[a-zA-Z]*t(?: +|(?==))""").findAll(code)) {
            checked++
            val verb = m.groupValues[1]
            val word = targetWord(code, m.range.last + 1)
            if (paneId.matches(word)) continue
            fun exact(t: String) = "=" in t && (verb in sessionVerbs || Regex(""":[\w.]*[\\'")}]*$""").containsMatchIn(t))
            val variable = Regex("""\$(\w+)(?:"[\s\S]*)?""").matchEntire(word)?.groupValues?.get(1)
            val ok = if (variable == null) exact(word) else {
                // a Kotlin variable or parameter: every value it is given in the file
                val values = Regex("""\b$variable(?:: String)? = ([^\n]*)""").findAll(code).map { it.groupValues[1] }
                    .map { v -> Regex("""^[A-Z_]+""").find(v)?.let { Regex("""const val ${it.value} = ([^\n]*)""").find(code)?.groupValues?.get(1) } ?: v }.toList()
                values.isNotEmpty() && values.all { v ->
                    if (verb in sessionVerbs) "=" in v else "=" in v && Regex(""":'?\\?"""").containsMatchIn(v)
                }
            }
            if (!ok) offenders += "[$verb] -t $word"
        }
        return offenders to checked
    }

    /** F5k: fail-closed — a target this scan cannot read as exact is an offender, however it is built. */
    @Test
    fun everyTargetIsExactForItsKindOfVerb() {
        var checked = 0
        val offenders = kotlinSources().flatMap { f ->
            val (bad, n) = inexactTargets(f.readText())
            checked += n
            bad.map { "${f.path}: $it" }
        }
        assertTrue(checked > 60, "the scan saw only $checked targets")
        assertTrue(
            offenders.isEmpty(),
            "tmux target that can reach another session: a window or pane verb needs `=name:` (`list-panes -t '=name'` takes a " +
                "session whose name only STARTS so once `name` is gone, tmux 3.5a), a session verb `=name`:\n" + offenders.joinToString("\n"),
        )
    }

    @Test
    fun theScanSeesEveryWayATargetIsBuilt() {
        val bad = listOf(
            """"tmux list-panes -t '=${'$'}escaped' -F x"""",
            """"${'$'}tm list-panes -s -t ${'$'}{sq("=" + tab.tmux)} -F x"""",
            """"${'$'}tm list-panes -s -t ${'$'}{sq("=${'$'}tmux")} -F x"""",
            """tmux list-panes -s -t "=§N" -F x""",
            """tmux list-panes -t="§N" -F x""",
            """tmux list-panes -st "=§N" -F x""",
            """tmux kill-window -t '=x'""",
            """tmux send-keys -t ${'$'}{sq("${'$'}tmux:")} Enter""",
            """tmux kill-session -t ${'$'}{sq(tmux)}""",
            "val n = \"'=\" + name + \"'\"\n\"tmux list-panes -t ${'$'}n -F x\"",
            "\"tmux list-panes \" +\n    \"-t '=x' -F y\"",
        )
        for (b in bad) assertTrue(inexactTargets(b).first.size == 1, "not caught: $b")
        val good = listOf(
            """"tmux list-panes -s -t '=${'$'}escaped:' -F x"""", """tmux send-keys -t "§P" Enter""",
            """tmux has-session -t="§N"""", "val n = \"'=\" + name + \":'\"\n\"tmux list-panes -t ${'$'}n -F x\"",
        )
        for (g in good) assertTrue(inexactTargets(g).let { it.first.isEmpty() && it.second == 1 }, "refused or not seen: $g")
    }
}
