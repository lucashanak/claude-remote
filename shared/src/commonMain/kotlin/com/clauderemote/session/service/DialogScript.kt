package com.clauderemote.session.service

import com.clauderemote.session.DialogKind
import com.clauderemote.session.DialogScreen
import com.clauderemote.session.DialogView

/**
 * What a card shows, as the server read it; an answer carries it back unchanged. [event] = the pane's newest hook event
 * (`perm 1798…`), [pane] = `%3:<pid>`, [print] = `<hash of the dialog without its focus and footer>-<hash of its text, however it is
 * wrapped>-<its place in the queue, 0 = not said>-<size of the pane>`.
 */
data class DialogToken(val event: String, val pane: String, val print: String) {
    /**
     * May [o] be this dialog, still there? A pane made narrower cuts the text off until Claude draws it again, so at another size a
     * dialog of the same event counts as the same. The server's marks are compared alike.
     */
    fun sameDialog(o: DialogToken): Boolean {
        val a = print.split('-')
        val b = o.print.split('-')
        fun part(p: List<String>, i: Int, none: String) = p.getOrElse(i) { none }
        val place = part(a, 2, "0")
        val other = part(b, 2, "0")
        return pane == o.pane && (place == other || place == "0" || other == "0") &&
            (part(a, 1, print) == part(b, 1, o.print) || event == o.event && part(a, 3, "") != part(b, 3, ""))
    }
}

/** One tap on a card = one step of the dialog. There is none for anything permanent, and none that approves a plan. */
sealed interface DialogAct {
    /** The one-time `1. Yes` of a permission. */
    data object Yes : DialogAct
    /** Escape: refuses a permission or a plan, dismisses a question. */
    data object No : DialogAct
    data class Pick(val n: Int) : DialogAct
    data class Toggle(val n: Int) : DialogAct
    data class Say(val n: Int, val text: String) : DialogAct
    /** The `Next` or `Submit` under check boxes. */
    data object Done : DialogAct
    /** Sends the reviewed answers. */
    data object Submit : DialogAct
}

/** How a step ended, with what the card says about it. Only after [SENT], [MAYBE], [UNMOVED] and [TYPED] something may have gone to the pane. */
enum class DialogOutcome(val message: String?) {
    SENT(null),
    /** Another dialog, another focus or a newer event: the reply holds what stands there now. */
    STALE("Dotaz se mezitím změnil – zkontroluj ho a zkus to znovu"),
    /** Somebody moved the pointer in the terminal: an Enter would take another option than the one-time yes. */
    FOCUS("V terminálu je vybraná jiná volba než Yes – odpověz tam, nebo tam výběr vrať"),
    ALREADY(RefuseReason.ALREADY_ANSWERED.message),
    BUSY("Právě odpovídá jiné zařízení"),
    /** The pane is scrolled back in tmux and takes no keys for Claude. */
    MODE("Terminál je odrolovaný – otevři ho a vrať se na konec"),
    /** The key went and nothing moved. */
    UNMOVED("Claude na odpověď nereaguje – zkontroluj terminál"),
    /** Nobody knows whether the key went, or the step ended after an arrow or a text of its own: never a refusal then. */
    MAYBE(RefuseReason.MAYBE_SENT.message),
    /** The text stands in the dialog and no Enter went. */
    TYPED("Text je v terminálu napsaný, ale neodeslaný – dokonči ho tam"),
    BADTEXT("Tenhle text poslat nejde"),
    /** With it the dialog would not fit the pane, and what is not seen is not sent. Nothing was typed. */
    TOOLONG("Text je na tenhle dialog moc dlouhý – zkrať ho, nebo odpověz v terminálu"),
    NOHOOKS(RefuseReason.NO_HOOKS.message),
    NOPANE(RefuseReason.NOT_VERIFIABLE.message),
    FAILED(RefuseReason.NOT_VERIFIABLE.message),
    /** Not from the server: the script never ran. */
    OFFLINE(RefuseReason.NOT_CONNECTED.message),
    OLD_INPUT(RefuseReason.OLD_INPUT.message),
}

/**
 * The server's side of a dialog card: reads the dialog of a pane and does one step in it. Every step names the dialog it was given
 * for ([DialogToken]) and runs under a lock of the pane: mark, check, key. The last look at the dialog and the key are ONE tmux call:
 * every row, the pointer's too, must stand where it stood, to the letter, so a dialog that took its place meanwhile gets no key. Of a
 * row that stands there twice tmux checks the first one; the look right before compares all of them, and its Yes takes a hold. A No
 * needs only the header, the question and the options, so it goes also where a Yes does not. Only arrows, Enter, Space, Escape and a
 * bracketed paste are sent, never a digit (on a permission `2` would allow for good). A step whose key went, or may have, leaves a mark, so the same
 * answer never goes twice, from any device (but a No after 30 s, when that dialog still stands there); a step cut off before its key leaves none. Goes on stdin ([StdinScript]). Measured on
 * Claude Code 2.1.358 with `tools/dialog-rig`: run it after every change here and for every new version.
 *
 * Answers in lines `CR_DLG …`: `SENDING` right before the deciding key, the [DialogOutcome], then what stands there now — `EV`,
 * `PANE`, `FP`, `MODE`, `KIND <kind> <focus> <options> sole|tabs Submit|Next|- <own answer> <why>|-` (kind `no` = it can only be
 * refused; why a permission takes no Yes: `withheld`, `big`, `pointer`, but `twice` = it does), and
 * `SCREEN` + the capture (gzip, base64).
 */
internal object DialogScript {
    private const val LINE = "CR_DLG "

    /** What the script saw: [scrolled] = the pane is in copy mode. */
    class State(val token: DialogToken, val scrolled: Boolean, val kind: DialogKind, val ansi: String) {
        val view: DialogView by lazy {
            val v = DialogScreen.parse(ansi, kind)
            // nothing could be checked against an event, so nothing would be sent
            when {
                token.event == "none" && v !is DialogView.Gone -> DialogScreen.unknown(ansi, DialogView.Why.NO_HOOKS)
                kind.name == "no" && v is DialogView.Unknown -> v.copy(refusable = token.event.startsWith("perm") || token.event.startsWith("ask"))
                else -> v
            }
        }
    }

    class Reply(val outcome: DialogOutcome?, val state: State?)

    fun read(tmux: String): String = script(tmux, "read", null)

    fun step(tmux: String, token: DialogToken, act: DialogAct): String = when (act) {
        DialogAct.Yes -> script(tmux, "yes", token)
        DialogAct.No -> script(tmux, "no", token)
        is DialogAct.Pick -> script(tmux, "opt", token, act.n)
        is DialogAct.Toggle -> script(tmux, "toggle", token, act.n)
        is DialogAct.Say -> script(tmux, "text", token, act.n, act.text)
        DialogAct.Done -> script(tmux, "done", token)
        DialogAct.Submit -> script(tmux, "submit", token)
    }

    private fun script(tmux: String, act: String, token: DialogToken?, n: Int = 0, text: String = ""): String {
        val sq = ManifestCommands::sq
        return "S=${sq(tmux)}; ACT=$act; EV=${sq(token?.event.orEmpty())}; FP=${sq(token?.print.orEmpty())}; PN=${sq(token?.pane.orEmpty())}; " +
            "N=$n; X=${java.util.Base64.getEncoder().encodeToString(text.toByteArray())}\n$BODY"
    }

    /** Reads the [stdout] of a step or a reading. Output that ends after `SENDING` may have been the answer. */
    fun parse(stdout: String): Reply {
        if (StdinScript.TRUNCATED in stdout) return Reply(DialogOutcome.FAILED, null)
        val lines = stdout.lines()
        val said = lines.filter { it.startsWith(LINE) }.map { it.removePrefix(LINE).trim() }
        val outcome = said.firstNotNullOfOrNull { w -> DialogOutcome.entries.firstOrNull { it.name == w } }
            ?: if ("SENDING" in said) DialogOutcome.MAYBE else null
        return Reply(outcome, state(lines, said))
    }

    private fun state(lines: List<String>, said: List<String>): State? {
        fun field(name: String) = said.firstOrNull { it.startsWith("$name ") }?.removePrefix("$name ")?.takeIf { it.isNotBlank() }
        val kind = field("KIND")?.split(' ')?.takeIf { it.size == 7 } ?: return null
        val packed = lines.getOrNull(lines.indexOf(LINE + "SCREEN").takeIf { it >= 0 }?.plus(1) ?: return null) ?: return null
        val ansi = try {
            java.util.zip.GZIPInputStream(java.util.Base64.getDecoder().decode(packed.trim()).inputStream()).readBytes().decodeToString()
        } catch (e: Exception) {
            return null // cut off on its way
        }
        return State(
            DialogToken(field("EV") ?: return null, field("PANE") ?: return null, field("FP") ?: return null),
            scrolled = field("MODE") != "0",
            DialogKind(
                kind[0], focus = kind[1].toIntOrNull() ?: 0, count = kind[2].toIntOrNull() ?: 0, tabs = kind[3] == "tabs",
                finish = kind[4].takeIf { it != "-" }, ownAnswer = kind[5] == "1", noYes = kind[6].takeIf { it != "-" },
            ),
            ansi,
        )
    }

    /** `§` stands for `$`. The rig takes the script from here. */
    private val BODY = """
        K=CR_DLG; E="§HOME/.cache/claude-remote/events"; D="§HOME/.cache/claude-remote/answered"; NB=§(printf '%s' "§S" | base64 -w0); M=; GO=; A=; ANY=; BF=; OLD=; T0=§SECONDS; umask 077
        # The mark goes back unless the key went or may have: a step cut off before it (its channel closed) leaves nothing behind. Only a
        # SIGKILL leaves it: then the dialog counts as answered, and only a No still goes (after a No once its mark is 30 s old).
        # A second signal would cut off the tidying up, so the first one silences them all.
        trap 'trap "" HUP INT PIPE TERM; [ -z "§M" ] || { [ -n "§GO" ] && [ "§A" != 0 ]; } || undo; [ -z "§BF" ] || drop "§BF"' EXIT; trap 'trap "" HUP INT PIPE TERM; exit 1' HUP INT PIPE TERM
        # OLD = the mark is the one of an earlier No: it goes back to its age, not away
        undo() { if [ -n "§OLD" ]; then touch -d '1 minute ago' "§M"; else rmdir "§M"; fi 2>/dev/null; }
        # a stopped server keeps the stdout of a dead client open: \001 says the end, not the closed pipe
        t() { ( timeout -k 1 2 tmux -u "§@" 2>/dev/null 9>&-; r=§?; printf '\1\n'; exit §r ) | sed -n '/\x01§/{s///;p;q};p' 9>&-; return "§{PIPESTATUS[0]}"; }
        say() { echo "§K §*"; }
        id() { printf '%s' "§*" | sha256sum | cut -c1-32; }
        # L = the pane's newest hook event
        rd() { L=; [ -f "§HOME/.claude-remote/hookev.off" ] || [ "§(stat -c %s "§E" 2>/dev/null || echo 0)" -ge 20969472 ] ||
          L=§(tac "§E" 2>/dev/null | awk -v n="§NB" '§1=="claude-remote-ev" && §3==n {print §2" "§4; exit}'); }
        # In a session with a name Claude draws a rule with it in the last row of the screen, under the dialog too: that one bounds nothing
        below() { LC_ALL=C awk '{ a[NR] = §0; if (/[^ ]/) k = NR } END { if (a[k] ~ /^( |─).* ─ *§/) a[k] = ""; for (i = 1; i <= NR; i++) print a[i] }'; }
        # One capture: Q pane:pid, MD copy-mode, SZ size, KD kind, F focused option, NO options (Submit/Next counts as NO+1), CL sole|tabs, SL Submit|Next|-,
        # TY 1 = the last option is the empty own answer, WY why it takes no Yes (`twice`: it does, a row of it stands there twice), CN place in the queue (0 = not said), AG 1 = an agent's dialog that may hide it,
        # RW rows below the last rule, H print of the dialog without focus and footer. TX, TB = its text without the last option (TB) and TX with it,
        # whatever the width: no header, blanks, bars. G = tmux's own condition that every row of it still stands where it stood, GN = the same of
        # its header, question and options: short and always there, so a No goes whatever else the dialog holds.
        look() {
          if [ "§1" = e ]; then C=§(t display-message -p -t "§P" '#{pane_id}:#{pane_pid} #{pane_in_mode} #{pane_width}x#{pane_height} #{pane_synchronized}' \; capture-pane -p -t "§P" \; capture-pane -p -e -t "§P")
          else C=§(t display-message -p -t "§P" '#{pane_id}:#{pane_pid} #{pane_in_mode} #{pane_width}x#{pane_height} #{pane_synchronized}' \; capture-pane -p -t "§P"); fi
          # a pane that is gone answers `:`; what came from a call that ran out of time may be half a screen: it is none
          LR=§?; set -- §{C%%§'\n'*}; Q=§{1#:}; [ "§LR" -lt 124 ] || Q=; MD=§2; SZ=§3; SY=§4; HT=§{SZ#*x}; HT=§{HT:-0}
          I=§(printf '%s\n' "§C" | head -n §((HT + 1)) | below | LC_ALL=C awk -v ht="§HT" '
            # is row s option k (pointer in column m)? its text goes to R, the focus to foc
            function opt(s, m, k,   r) {
              if (substr(s, 1, m) !~ /^ *§/) return 0
              r = substr(s, m + 1); foc = 0
              if (index(r, "❯ ") == 1) { foc = 1; r = substr(r, 5) } else if (index(r, "  ") == 1) r = substr(r, 3); else return 0
              if (k == 0) { R = r; return r == "   Submit" || r == "   Next" }
              if (index(r, k ". ") != 1) return 0
              R = substr(r, length(k ". ") + 1); return 1
            }
            # tmux: does the row s stand in line k (its first one)? As a whole and to the letter, also in what a format or a regex reads otherwise
            function row(s, k) {
              gsub(/[\\^§.\[|()*+?{]/, "\\\\&", s); gsub(/#/, "##", s); gsub(/,/, "#,", s); gsub(/}/, "#}", s)
              return "#{==:#{C/r:^" s "§}," k "}"
            }
            function all(a, b,   m) { if (a >= b) return q[a]; m = int((a + b) / 2); return "#{&&:" all(a, m) "," all(m + 1, b) "}" }
            function bare(s) { gsub(/[ \t]+|│/, "", s); return s }
            NR == 1 { next }
            NR > ht + 1 { exit }
            { sub(/[ \t]+§/, ""); if (!(§0 in at)) at[§0] = NR - 1 }
            function len(s) { gsub(/[\200-\277]/, "", s); return length(s) }
            # does the last paragraph above the row e say that Claude takes no key for the dialog yet? Further up it is a message
            function waits(e,   j) {
              for (j = e - 1; j >= 0 && l[j] == ""; j--);
              for (; j >= 0 && l[j] != ""; j--) if (l[j] ~ /^ *(Send or clear your message|You can answer in a moment)/) return 1
              return 0
            }
            # an input box = a row with the prompt sign and NBSP right under a rule, a rule below it; with a text in it a dialog waits above it.
            # The name of the session may cover its upper rule, whole or all but a few signs: ` <name>… ─`, `── <name> ─` ([InputBoxAwk])
            /^(────|▔▔▔▔)/ {
              box = n && index(l[0], "❯\302\240") == 1; b = 0
              for (i = n - 1; i > 0 && !box; i--) if (index(l[i], "❯\302\240") == 1) { box = §0 ~ /^(─)+§/ && l[i-1] ~ /^( |─).* ─§/ && 2 * len(l[i-1]) >= len(§0); b = i; break }
              if (!box) held = waits(n); else if (b) held = waits(b - 1)
              n = 0; pl = index(§0, "▔") == 1; next
            }
            { ln[n] = NR - 1; l[n++] = §0 }
            END {
              kind = "none"; why = "-"; m = 0; no = 0; fo = 0; sl = "-"; ty = 0; lo = -1; cn = 0; ag = 0; tabs = 0
              while (n && l[n-1] == "") n--
              f = n; h = -1; d = d0 = w = y = o = -1
              for (i = 0; i < n; i++) {
                if (l[i] == "") f = i; else if (h < 0) h = i
                if (l[i] ~ /^ *❯/) c++
                if (l[i] ~ /^ *(↑ [0-9]+ more line|[+][0-9]+ more option)/) bad = i
                if (l[i] ~ /approval withheld|cannot be shown|… *\[?\+[0-9]+ (char|line)/) why = "withheld"
                if (l[i] ~ /^╌╌╌╌/) { if (d0 < 0) d0 = i; d = i; fr++ }
                if (l[i] ~ /^ *Do you want to /) w = i
                if (l[i] == "   Would you like to proceed?") y = i
              }
              # in plan mode a question starts with the path of the plan
              if (l[h] ~ /^  Planning: /) for (i = h; i < f; i++) if (l[i] ~ /^  Ask( · |  )/) { h = i; break }
              if (bad) f = bad   # the options may end right at the counter, without an empty row
              foot = ""; for (i = f; i < n; i++) { s = l[i]; sub(/^ +/, "", s); foot = foot s " " }
              if (foot ~ /One-time |not (all )?shown/) why = "withheld"
              if (box) kind = held ? "draft" : "box"
              else if (h >= 0 && !bad && c == 1 && foot ~ /esc (to )?(cancel|…)|^ *One-time .*…/) {
                if (pl && l[h] ~ /^   Ready to code\?( +[0-9]+ of [0-9]+)?§/ && y > h) { m = 3; from = y; try = "plan" }
                else if (!pl && l[h] ~ /^  Ask( · |  )/) { m = 2; from = h; try = "one" }
                else if (!pl && l[h] ~ /^ [^ ]/ && fr == 2 && d0 > h && w > d) { m = 1; from = w; try = "perm" }
                if (m) for (i = from + 1; i < f; i++) if (opt(l[i], m, 1)) o = i
                if (o > 0) {
                  kind = try
                  for (i = o; i < f; i++) {
                    if (opt(l[i], m, no + 1) && sl == "-") { no++; lo = i; lab[no] = R; if (foc) fo = no }
                    else if (m == 2 && sl == "-" && opt(l[i], m, 0)) { sl = substr(R, 4); if (foc) fo = no + 1 }
                    else if (sl == "-" && (l[i] == "" ? m == 2 : substr(l[i], 1, m + 5) ~ /^ *§/)) continue
                    else kind = "none"
                  }
                  for (i = 1; i <= no; i++) if (lab[i] ~ /^\[( |✔)\] /) br++
                  x = lab[no]; if (sl != "-") sub(/^\[[^]]*\] /, "", x); ty = x == "Type something else"
                  if (!fo || no < 2) kind = "none"
                  else if (kind == "perm" && (lab[1] != "Yes" || lab[no] !~ /^No(§|,| )/)) kind = "none"
                  else if (kind == "one") {
                    tabs = l[h] !~ /^  Ask · /
                    if (sl != "-") kind = br == no && (sl == "Next") == tabs ? "many" : "none"
                    else if (no == 2 && lab[1] == "Submit answers" && lab[2] == "Cancel") kind = tabs ? "review" : "none"
                  }
                }
              }
              # Claude waits, but not in a shape that can be answered: cut off, or with a second pointer in its text. It can be refused.
              if (kind == "none" && !box && foot ~ /esc (to )?(cancel|…)|^ *One-time .*…/) {
                for (i = 0; i < f; i++) {
                  if (l[i] ~ /^ *❯ [0-9]+[.] /) pt = i + 1
                  if (w >= 0 && i > w && l[i] ~ /^ *(❯ )?[0-9]+[.] No(§|,| )/ || l[i] ~ /^ *(❯ )?[0-9]+[.] (\[[^]]*\] )?Type something else§/) ours = 1
                }
                if (pt && (ours || bad && w >= 0 && pt > w + 1 || y >= 0 && pt > y || l[h] ~ /^  Ask( · |  )/)) { kind = "no"; why = bad ? "cut" : c > 1 ? "pointer" : "shape"; no = fo = ty = tabs = 0; sl = "-"; lo = -1 }
              }
              if (h >= 0 && match(l[h], / [0-9]+ of [0-9]+§/)) cn = substr(l[h], RSTART) + 0
              else ag = l[h] ~ / · from /
              if (kind != "none" && kind != "box" && kind != "draft") {
                # tmux tells only the first line a text stands in: a row there twice, or an empty one in the content, is not in the condition.
                # So another dialog that differs only in such rows is not told from this one at the key (why = `twice`: its Yes takes a hold)
                for (i = h; i < f; i++) {
                  p = l[i] ~ /^ *(❯ )?[0-9]+[.] /; ok = l[i] != "" && at[l[i]] == ln[i]
                  if (ok && (p || i == w || i == y || i == h && !bad)) q[++nq] = row(l[i], ln[i])
                  # a pointer that moves changes its own row and that of another option: one of them has to be in it
                  if ((p || m == 2 && opt(l[i], m, 0)) && !ok && (m == 2 || i > w)) if (l[i] ~ /^ *❯/) twin = 1; else miss = 1
                }
                gn = all(1, nq); nq = 0; q[1] = ""
                for (i = h; i < n; i++) {
                  if (l[i] != "" && at[l[i]] == ln[i]) q[++nq] = row(l[i], ln[i])
                  else if (i > d0 && i < d || l[i] != "" && i != d) twice = 1
                }
                g = all(1, nq)
                if (length(g) > 60000) { g = ""; if (kind == "perm") { if (why == "-") why = "big" } else if (kind != "no") { kind = "no"; why = "big" } }
                if (kind == "perm" && why == "-" && twice) why = twin && miss ? "pointer" : "twice"
                if (kind ~ /^(one|many|review)§/ && twin && miss) why = "pointer"
              }
              print kind, fo, no, (tabs ? "tabs" : "sole"), sl, ty, why, cn, ag, n
              print "G" g; print "N" gn
              for (i = h + 1; i < f; i++) { s = l[i]; if (match(s, /^ *❯/)) s = substr(s, RLENGTH + 1); s = bare(s); tx = tx s; if (lo < 0 || i < lo) tb = tb s }
              print "X" tx; print "B" tb
              for (i = 0; i < f; i++) { s = l[i]; if (match(s, /^ *❯/)) s = substr(s, 1, RLENGTH - 3) " " substr(s, RLENGTH + 1); print "H" s }
            }')
          set -- §{I%%§'\n'*}; KD=§{1:-none}; F=§2; NO=§3; CL=§4; SL=§5; TY=§6; WY=§7; CN=§8; AG=§9; shift 9; RW=§1
          # a loaded machine has to look often enough within the 5 s of `key`: no process per line
          mapfile -t V < <(printf '%s\n' "§I"); G=§{V[1]#G}; GN=§{V[2]#N}; TX=§{V[3]#X}; TB=§{V[4]#B}; V=("§{V[@]:5}")
          H=§({ [ §{#V[@]} = 0 ] || printf '%s\n' "§{V[@]#H}"; } | sha256sum | cut -c1-32); }
        show() { look e; rd; case "§KD §WY" in one\ pointer|many\ pointer|review\ pointer) KD=no; F=0; NO=0; CL=sole; SL=-; TY=0;; esac; say "EV §{L:-none}"; say "PANE §Q"; say "FP §H-§(id "§TX")-§{CN:-0}-§SZ"; say "MODE §{MD:-1}"; say "KIND §KD §{F:-0} §{NO:-0} §{CL:-sole} §{SL:--} §{TY:-0} §{WY:--}"
          say SCREEN; printf '%s\n' "§C" | tail -n +§((HT + 2)) | gzip -c | base64 -w0; echo; }
        # ANY = a key or a text went, or may have: then nothing is a refusal any more
        stop() { w=§1; [ -z "§ANY" ] || case "§w" in SENT|UNMOVED|TYPED) ;; *) w=MAYBE;; esac; say "§w"; show; exit 0; }
        bail() { GO=; stop "§{1:-§W}"; }
        # no pane; a server that does not answer in time (124, 137) is no missing one
        none() { W=NOPANE; [ "§LR" -lt 124 ] || W=FAILED; }
        # still the dialog of the card, in the same pane, with no event since, and the pane takes keys (with synchronize-panes others would too)
        ck() { look; rd; W=STALE; [ -n "§Q" ] || { none; return 1; }; [ "§SY" = 0 ] || { W=FAILED; return 1; }; [ "§MD" = 0 ] || { W=MODE; return 1; }; [ -n "§L" ] || { W=NOHOOKS; return 1; }
          [ "§{L%% *}" != end ] && [ "§L" = "§EV" ] && [ "§H" = "§{FP%%-*}" ] && [ "§Q" = "§PN" ]; }
        # One tmux call looks at all rows of the last `look` once more, the pointer with them, and only then runs §1: A = 1 done, 0 not, x tmux refused
        # the call, empty unknown. A dialog that only moved up or down meanwhile is looked at again (for a No also one whose pointer moved).
        # The condition holds the screen: it goes on stdin, so no process has it on its command line; the messages of tmux (show-messages) keep it.
        # Where a moved pointer would not be noticed only a No and arrows go: after an arrow the pointer is looked for again. No key goes when
        # the app no longer waits for the answer. tmux refused only when its server still has the pane; else the key may have gone.
        press() { for _ in 1 2 3; do A=; r=§G; [ "§ACT" = no ] && r=§GN; case "§ACT §WY §1" in no\ *|*\ Up|*\ Down) ;; *\ pointer\ *) r=;; esac; if [ -z "§r" ]; then A=0; return; fi
            [ §((SECONDS - T0)) -lt 17 ] || exit 1
            r="#{&&:#{&&:#{==:#{pane_in_mode}#{pane_synchronized},00},#{==:#{pane_pid},§{PN#*:}}},§r}"; q=\'\\\'\'; r=§{r//\'/"§q"}; GO=§2; any=§ANY; ANY=1
            A=§(printf "if-shell -F -t '%s' '%s' '%s ; display-message -p 1' 'display-message -p 0'\n" "§P" "§r" "§1" | t source-file -)
            [ "§?§A" = 1 ] && [ "§(t display-message -p -t "§P" '#{pane_id}:#{pane_pid}')" = "§PN" ] && A=x
            case "§A" in 0|x) ANY=§any;; esac; [ "§A" = 0 ] || return
            GO=; g=§F; ck && { [ "§F" = "§g" ] || [ "§ACT" = no ]; } || return; done; }
        move() { for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do ck || bail; [ "§F" = "§1" ] && return
            f=§F; d=Down; [ "§f" -gt "§1" ] && d=Up
            press "send-keys -t §P §d"; [ "§A" = 1 ] || bail STALE
            s=§SECONDS; while [ §((SECONDS - s)) -lt 3 ]; do sleep .05; look; [ "§F" != "§f" ] && break; done; done; bail STALE; }
        # Has the key done something? The input box, another place in the queue and an answered question say so; another text only in a pane of the
        # same size (made narrower, it cuts the text off by itself). The very same dialog once more has an event of its own: when it stays, and
        # no queue could hide the first one behind it.
        moved() { [ "§KD" = box ] && return; [ "§KD" = draft ] && return 1
          [ "§CN" != "§c" ] && [ "§CN" != 0 ] && [ "§c" != 0 ] && return
          case "§kd §L" in one\ askdone*|many\ askdone*|review\ askdone*) return 0;; esac
          [ "§SZ" = "§z" ] || return
          if [ "§ACT" = text ] && [ "§KD" != none ]; then [ "§TB" != "§b" ]; else [ "§TX" != "§x" ]; fi && return
          case "§L" in "§EV") return 1;; perm*|ask*) [ "§KD§CN§c§AG" = "§{kd}000" ] && [ §((again += 1)) -ge 12 ];; *) return 1;; esac; }
        # §1 key, §2 = end when the step closes the dialog: its mark stays
        key() { kd=§KD; x=§TX; b=§TB; c=§CN; z=§SZ; again=0; say SENDING; press "send-keys -t §P §1" 1
          case "§A" in 1) ;; 0) look; [ "§H" = "§{FP%%-*}" ] && [ "§ACT" = yes ] && [ "§F" != 1 ] && [ "§MD" = 0 ] && bail FOCUS; bail;; x) bail FAILED;; *) stop MAYBE;; esac
          s=§SECONDS; while [ §((SECONDS - s)) -lt 5 ]; do sleep .1; look; [ -n "§Q" ] || stop MAYBE; rd
            moved || continue
            for _ in 1 2 3 4 5 6; do h=§H; sleep .08; look; [ "§H" = "§h" ] && break; done; rd
            moved || continue
            [ "§2" = end ] || GO=; stop SENT; done
          { [ "§KD" = none ] || [ "§SZ" != "§z" ]; } && stop MAYBE; stop UNMOVED; }
        drop() { t delete-buffer -b "§1"; }
        # do §2 more rows fit the pane (its width and height §1) above the §3 the dialog has?
        fits() { printf '%s' "§X" | base64 -d | LC_ALL=C awk -v w="§{1%x*}" -v ht="§{1#*x}" -v used="§2" '
            { r++; col = 0; n = split(§0, a, / /); for (i = 1; i <= n; i++) { s = a[i]; wide = gsub(/[\340-\367]/, "&", s); gsub(/[\200-\277]/, "", s); k = length(s) + wide + (i > 1)
              if (col + k > w - 12 && col) { r++; col = 0 } while (k > w - 12) { r++; k -= w - 12 } col += k } }
            END { exit !(used + r + 2 <= ht) }'; }
        P=§(t list-panes -s -t "=§S:" -F '#{pane_id}'); LR=§?; P=§{P%%§'\n'*}; [ -n "§P" ] || { none; say "§W"; exit 0; }
        [ "§ACT" = read ] && { show; [ -n "§Q" ] || { none; say "§W"; }; exit 0; }
        # texts of steps that were killed
        for b in §(t list-buffers -F '#{buffer_name}' | sed -n 's/^cr\([0-9][0-9]*\)§/\1/p'); do [ -e "/proc/§b" ] || drop "cr§b"; done
        mkdir -p "§D"; look; exec 9>"§D/lock-§{Q##*:}" || stop FAILED; flock -n 9 || stop BUSY
        find "§D" -mindepth 1 -maxdepth 1 -type d -mmin +1440 -exec rmdir {} + 2>/dev/null
        # The mark: session, event | place in the queue | text | size of the pane. Where a place is not said, any counts, and so does any text at
        # another size. A tick closes nothing and leaves none. The mark of a No stops everything else too; a No after a Yes may
        # still go. A No may go again when its mark is over 30 s old: its key may never have left, and Escape approves nothing. That mark stays
        # and is as new again, so of two devices only one sends it.
        n="§D/§(id "§NB §EV §PN no")"; m="§D/§(id "§NB §EV §PN ")"; IFS=- read -r _ x c z <<< "§FP"; o=
        case "§ACT" in no) m=§n; n=;; toggle) m=;; esac
        for f in §{m:+"§m"-*} §{n:+"§n"-*}; do [ -d "§f" ] || continue; IFS=- read -r _ cc xx zz <<< "§{f##*/}"
          { [ "§c" = "§cc" ] || [ "§c" = 0 ] || [ "§cc" = 0 ]; } && { [ "§x" = "§xx" ] || [ "§z" != "§zz" ]; } || continue
          [ "§ACT" = no ] && [ §((§(date +%s) - §(stat -c %Y "§f"))) -gt 30 ] || stop ALREADY; o=§f; done
        if [ -n "§o" ]; then touch "§o" || stop FAILED; M=§o; OLD=1
        elif [ "§ACT" != toggle ]; then mkdir "§m-§c-§x-§z" 2>/dev/null || stop ALREADY; M="§m-§c-§x-§z"; fi
        ck || bail; e=; [ "§CL" = sole ] && e=end; [ -n "§N" ] || N=0
        case "§ACT §KD" in
         'yes perm') [ "§WY" = - ] || [ "§WY" = twice ] || bail; [ "§F" = 1 ] || bail FOCUS; key Enter end;;
         'no perm'|'no one'|'no many'|'no review'|'no plan') key Escape end;;
         # not the trust dialog or a menu, where Escape is no refusal: only what a hook announced
         'no no') case "§L" in perm*|ask*) key Escape end;; esac;;
         'opt one') [ "§N" -ge 1 ] && [ "§N" -le §((NO - TY)) ] || bail; move "§N"; key Enter §e;;
         'toggle many') [ "§N" -ge 1 ] && [ "§N" -le §((NO - TY)) ] || bail; move "§N"; key Space;;
         'done many') move §((NO + 1)); key Enter §e;;
         'submit review') [ "§F" = 1 ] || bail; key Enter end;;
         'text one') [ "§TY" = 1 ] || bail; [ §{#X} -le 11000 ] || bail TOOLONG
          # at the end a backslash makes the Enter a new line
          printf '%s' "§X" | base64 -d 2>/dev/null | LC_ALL=C tr '\000' '\001' | LC_ALL=C awk '/[\001-\010\013-\037\177]|\302[\200-\237]/ {b=1} /[^ \t]/ {s=1; e=/\\[ \t]*§/} END {exit b || !s || e}' || bail BADTEXT
          fits "§SZ" "§RW" || bail TOOLONG
          move "§NO"; b=§TB; BF=cr§§; printf '%s' "§X" | base64 -d | t load-buffer -b "§BF" - || bail FAILED
          press "paste-buffer -p -r -d -b §BF -t §P"; [ "§A" = 1 ] && BF=; [ "§A" = 0 ] && bail; [ "§A" = x ] && bail FAILED; [ "§A" = 1 ] || bail MAYBE
          s=§SECONDS; while [ §((SECONDS - s)) -lt 5 ]; do sleep .1; h=§H; look; [ "§TY" = 0 ] && [ "§H" = "§h" ] && break; done; rd
          [ "§KD" = one ] && [ "§TB" = "§b" ] && [ "§TY" = 0 ] && [ "§F" = "§NO" ] && [ "§L" = "§EV" ] && [ "§MD" = 0 ] || bail TYPED
          key Enter §e; bail TYPED;;
        esac
        bail
    """.trimIndent().replace('§', '$')
}
