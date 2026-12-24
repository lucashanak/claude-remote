package com.clauderemote.session.service.crp.rpc

/**
 * The deny-scan of `rpc exec` (B0-spec §6.2): a port of `gen.py: deny_scan` — an ASCII tokenizer, not a regex. Returns
 * null (allowed) or the rule that refused the command, exactly the strings the golden vectors 19–23, 38 and 39 record
 * (`tag:<t>`, `text:<w>`, `cmdvar`, `cmd:<w>`, `depth`, `tmux-flag:<f>`, `tmux-verb:<v>`, `tmux-args:<verb>`).
 *
 * What it guarantees (RA-4, a property of the shared algorithm, not of this port): an ALLOWLIST of tags and of tmux
 * verbs/flags, and a DENYLIST of texts (searched in the raw command) and of command words. It is a net against client
 * bugs, not an authorisation boundary and not an allowlist of commands: a quote splits a denied text (`system''ctl`),
 * `kill` behind a prefix (`timeout 3 kill 1`) or inside a quoted `$(…)` passes, quoted contents are scanned without the
 * command-word rule, and the stdin of an RPC is never scanned (`sh` with a script on stdin passes). A stricter rule
 * (e.g. `stdin-shell`) is B1b's to add to `gen.py` and Go with a golden vector; this port then takes it 1:1.
 *
 * One change against the revision-2 reference (KK-01, accepted by B1b on 2026-12-05 19:58Z for `gen.py` and Go): a word
 * at a command position whose plain lead (the text before its first quote or backslash) starts with a redirection
 * operator (`<"$F"` after `done`, `2>"$E"` after `fi`, `>"$F"` after `}`) does not take the command position and gets no
 * `cmdvar`/`cmd:` check; when the operator stands alone and unquoted (`< "$F"`, `<< EOF`) the next word is its target and
 * is treated the same. Without it the `redraw` builder (`... done <"$CR_F"`) is refused for every session name. This is
 * a line-for-line port of B1b's `REDIR_OP`/`lead` change; vector 39 holds the f58cdb1 builder shapes since b25ba16 (RK-11).
 */
internal object DenyScan {
    val RPC_TAGS: Set<String> = setOf(
        "reconcile", "git.status", "health", "redraw", "probe.has-session", "probe.transcript", "remote.scroll",
        "logship", "flags",
        // feature rpc.cmd ([CrpPrescan.RULES] has their limits)
        "manifest.read", "close.state", "closed.list", "sess.list", "pane.probe", "dir.list", "cmds.list", "history.list",
        "accounts.list", "omc.status", "claudemd.read", "fav.write", "fav.move", "claudemd.save",
    )
    private val RPC_TMUX_VERBS = setOf(
        "list-sessions", "list-panes", "list-clients", "list-windows", "has-session", "display-message",
        "show-environment", "capture-pane", "refresh-client", "send-keys", "copy-mode",
    )
    private val RPC_FORBIDDEN_TEXT = listOf(
        "kill-server", "start-server", "new-session", "kill-session", "respawn-pane", "respawn-window",
        "rename-session", "resize-window", "window-size", "source-file", "run-shell", "if-shell",
        "new-window", "split-window", "systemd-run", "systemctl", "daemon-reload", "set-option", "set-window-option",
        "#(", "copy-pipe", "pipe-pane", "respawn", "tmux-sockheal", "drift.sh", "restore.sh", "/tmux-", "TMUX_TMPDIR",
        "pkill", "killall", "kill -", ".credentials", "loginctl",
    )
    private val FORBIDDEN_CMD_WORDS = setOf("eval", "source", ".", "kill", "pkill", "killall", "loginctl")
    private val SHELLS = setOf("sh", "bash", "dash", "zsh", "ksh")
    private val KEYWORDS_CMD = setOf("if", "then", "else", "elif", "do", "while", "until", "!", "{", "}", "time", "fi", "done", "esac")
    private val KEYWORDS_NONCMD = setOf("case", "for", "select")
    private val SCROLL_KEYS = setOf("page-up", "page-down", "halfpage-up", "halfpage-down", "scroll-up", "scroll-down", "cancel")
    private val ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=")
    private val REDIR = Regex("^[0-9]*(?:>>|<>|>&|<&|>|<)")
    private val REDIR_OP = Regex("^[0-9]*(?:<<<|<<-|<<|>>|<>|>&|<&|>\\||>|<)")
    private val FLAG_CLUSTER = Regex("-[A-Za-z]+")

    private class Denied(val rule: String) : Exception(rule, null, false, false)

    /**
     * A word: [text] with quotes and backslashes resolved, its quoted [parts], and its [lead] = the plain prefix before
     * its first quote or backslash (the whole text when it has none).
     */
    private class Word(val text: String, val parts: List<String>, val lead: String)

    private sealed interface Tok
    private class W(val w: Word) : Tok
    private class Op(val op: String) : Tok

    /** null = allowed; otherwise the rule that refused [cmd] under [tag]. */
    fun scan(tag: String, cmd: String): String? {
        if (tag !in RPC_TAGS) return "tag:$tag"
        for (word in RPC_FORBIDDEN_TEXT) if (cmd.contains(word)) return "text:$word"
        return try {
            scanCmd(cmd, tag, full = true, depth = 0)
            null
        } catch (d: Denied) {
            d.rule
        }
    }

    /** `gen.py: sh_tokens`. Blanks: space and tab. Operators: newline ; & | ( ) ` and `$(`. */
    private fun tokens(s: String): List<Tok> {
        val out = ArrayList<Tok>()
        val cur = StringBuilder()
        val parts = ArrayList<String>()
        var inWord = false
        var lead: String? = null
        var i = 0
        val n = s.length
        fun end() {
            if (inWord) {
                val text = cur.toString()
                out += W(Word(text, parts.toList(), lead ?: text))
            }
            cur.setLength(0); parts.clear(); inWord = false; lead = null
        }
        fun plainEnd() { if (lead == null) lead = cur.toString() }
        while (i < n) {
            val c = s[i]
            when {
                c == ' ' || c == '\t' -> { end(); i++ }
                c == '$' && i + 1 < n && s[i + 1] == '(' -> { end(); out += Op("$("); i += 2 }
                c == '\n' || c == ';' || c == '&' || c == '|' || c == '(' || c == ')' || c == '`' -> { end(); out += Op(c.toString()); i++ }
                c == '\'' -> {
                    plainEnd()
                    var j = s.indexOf('\'', i + 1)
                    if (j < 0) j = n
                    val content = s.substring(i + 1, j)
                    cur.append(content); parts += content; inWord = true
                    i = j + 1
                }
                c == '"' -> {
                    plainEnd()
                    var j = i + 1
                    val b = StringBuilder()
                    while (j < n && s[j] != '"') {
                        if (s[j] == '\\' && j + 1 < n && s[j + 1] in "\"\\$`") { b.append(s[j + 1]); j += 2 }
                        else { b.append(s[j]); j++ }
                    }
                    val content = b.toString()
                    cur.append(content); parts += content; inWord = true
                    i = j + 1
                }
                c == '\\' -> {
                    plainEnd()
                    if (i + 1 < n && s[i + 1] == '\n') {
                        i += 2
                    } else {
                        if (i + 1 < n) cur.append(s[i + 1])
                        inWord = true
                        i += 2
                    }
                }
                else -> { cur.append(c); inWord = true; i++ }
            }
        }
        end()
        return out
    }

    private class Simple(val w: Word, val atCmd: Boolean)

    private fun scanCmd(cmd: String, tag: String, full: Boolean, depth: Int) {
        if (depth > 4) throw Denied("depth")
        val toks = tokens(cmd)
        var cmdPos = true
        var redirTarget = false
        val simple = ArrayList<Simple>()
        var idx = 0
        while (idx <= toks.size) {
            val tok = if (idx < toks.size) toks[idx] else Op("\n")
            idx++
            if (tok is Op) {
                if (simple.isNotEmpty()) checkSimple(simple, tag, full, depth)
                simple.clear()
                cmdPos = tok.op != ")"
                redirTarget = false
                continue
            }
            val w = (tok as W).w
            if (redirTarget) { // the target of a lone redirection operator (KK-01)
                simple += Simple(w, false)
                redirTarget = false
                continue
            }
            val m = if (cmdPos) REDIR_OP.find(w.lead) else null
            if (m != null) { // a redirection and its target never take the command position (KK-01)
                simple += Simple(w, false)
                redirTarget = w.parts.isEmpty() && m.range.last + 1 == w.text.length // `>''` names its (empty) target
                continue
            }
            simple += Simple(w, cmdPos)
            if (cmdPos) {
                if (ASSIGN.containsMatchIn(w.text) || w.text in KEYWORDS_CMD) continue
                cmdPos = false
            }
        }
    }

    private fun checkSimple(simple: List<Simple>, tag: String, full: Boolean, depth: Int) {
        val words = simple.map { it.w.text }
        for ((k, s) in simple.withIndex()) {
            val text = s.w.text
            val base = text.substringAfterLast('/')
            if (full && s.atCmd && !ASSIGN.containsMatchIn(text) && text !in KEYWORDS_CMD && text !in KEYWORDS_NONCMD) {
                if ('$' in text || '`' in text) throw Denied("cmdvar")
                if (base in FORBIDDEN_CMD_WORDS) throw Denied("cmd:$base")
            }
            if (base == "tmux") tmuxCheck(words.subList(k + 1, words.size), tag)
            if (base in SHELLS) {
                for (j in k + 1 until simple.size - 1) {
                    if (FLAG_CLUSTER.matches(words[j]) && 'c' in words[j]) {
                        scanCmd(words[j + 1], tag, full = true, depth = depth + 1)
                        break
                    }
                }
            }
            for (content in s.w.parts) scanCmd(content, tag, full = false, depth = depth + 1)
        }
    }

    /** `gen.py: _tmux_check` — [words] = the words after a `tmux` word up to the next shell operator. */
    private fun tmuxCheck(words: List<String>, tag: String) {
        var i = 0
        while (i < words.size && words[i].startsWith("-")) {
            if (words[i] != "-u" && words[i] != "-N") throw Denied("tmux-flag:" + words[i])
            i++
        }
        while (true) {
            if (i >= words.size || words[i] == "" || words[i] == ";") {
                throw Denied("tmux-verb:" + (if (i < words.size) words[i] else ""))
            }
            var verb = words[i]
            i++
            var sep = false
            if (verb.endsWith(";")) { verb = verb.dropLast(1); sep = true }
            if (verb !in RPC_TMUX_VERBS) throw Denied("tmux-verb:$verb")
            val args = ArrayList<String>()
            while (!sep && i < words.size) {
                var w = words[i]
                i++
                if (w.endsWith(";")) {
                    sep = true
                    w = w.dropLast(1)
                    if (w.isEmpty()) break
                }
                args += w
            }
            val clean = ArrayList<String>()
            var k = 0
            while (k < args.size) { // drop redirections: `2>/dev/null`, `> f`
                val m = REDIR.find(args[k])
                if (m != null) {
                    k += if (m.range.last + 1 == args[k].length) 2 else 1
                    continue
                }
                clean += args[k]
                k++
            }
            for (a in clean) {
                if (FLAG_CLUSTER.matches(a) && ('A' in a || 'g' in a)) throw Denied("tmux-flag:" + (if ('A' in a) "-A" else "-g"))
            }
            if (verb == "send-keys") {
                if (tag != "remote.scroll" || clean.size != 4 || clean[0] != "-t" || clean[2] != "-X" || clean[3] !in SCROLL_KEYS) {
                    throw Denied("tmux-args:send-keys")
                }
            }
            if (verb == "refresh-client") {
                var q = 0
                while (q < clean.size) {
                    when {
                        clean[q] == "-t" && q + 1 < clean.size -> q += 2
                        clean[q] == "-S" -> q += 1
                        else -> throw Denied("tmux-args:refresh-client")
                    }
                }
            }
            if (!sep) return
        }
    }
}
