// Package rpc is `rpc exec` (spec §6.1, §6.2, §6.4; dodatek 1 A5–A9): the allowlist (an exact port of gen.py
// deny_scan), the child starter, its limits, the record of running children and the one function that signals them.
// It registers itself with the daemon (daemon.RegisterRPC); cli imports it for that side effect.
package rpc

import (
	"regexp"
	"strings"
)

// The deny_scan tables, byte for byte the lists of protocol/crp/golden/gen.py (spec §6.2). A safety net against
// client bugs, not an authorisation boundary. crdlint allows the tmux words only in these vars.
var (
	rpcTags = map[string]bool{
		"reconcile": true, "git.status": true, "health": true, "redraw": true, "probe.has-session": true,
		"probe.transcript": true, "remote.scroll": true, "logship": true, "flags": true,
		// feature rpc.cmd (tagRules has their limits)
		"manifest.read": true, "close.state": true, "closed.list": true, "sess.list": true, "pane.probe": true,
		"dir.list": true, "cmds.list": true, "history.list": true, "accounts.list": true, "omc.status": true,
		"claudemd.read": true, "fav.write": true, "fav.move": true, "claudemd.save": true,
	}
	rpcTmuxVerbs = map[string]bool{
		"list-sessions": true, "list-panes": true, "list-clients": true, "list-windows": true, "has-session": true,
		"display-message": true, "show-environment": true, "capture-pane": true, "refresh-client": true,
		"send-keys": true, "copy-mode": true,
	}
	rpcForbiddenText = []string{
		"kill-server", "start-server", "new-session", "kill-session", "respawn-pane", "respawn-window",
		"rename-session", "resize-window", "window-size", "source-file", "run-shell", "if-shell",
		"new-window", "split-window", "systemd-run", "systemctl", "daemon-reload", "set-option", "set-window-option",
		"#(", "copy-pipe", "pipe-pane", "respawn", "tmux-sockheal", "drift.sh", "restore.sh", "/tmux-", "TMUX_TMPDIR",
		"pkill", "killall", "kill -", ".credentials", "loginctl",
	}
	forbiddenCmdWords = map[string]bool{"eval": true, "source": true, ".": true, "kill": true, "pkill": true,
		"killall": true, "loginctl": true}
	shellWords   = map[string]bool{"sh": true, "bash": true, "dash": true, "zsh": true, "ksh": true}
	tmuxWord     = "tmux"
	keywordsCmd  = map[string]bool{"if": true, "then": true, "else": true, "elif": true, "do": true, "while": true, "until": true, "!": true, "{": true, "}": true, "time": true, "fi": true, "done": true, "esac": true}
	keywordsNon  = map[string]bool{"case": true, "for": true, "select": true}
	scrollKeys   = map[string]bool{"page-up": true, "page-down": true, "halfpage-up": true, "halfpage-down": true, "scroll-up": true, "scroll-down": true, "cancel": true}
	assignRe     = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*=`)
	redirRe      = regexp.MustCompile(`^[0-9]*(?:>>|<>|>&|<&|>|<)`)
	redirOpRe    = regexp.MustCompile(`^[0-9]*(?:<<<|<<-|<<|>>|<>|>&|<&|>\||>|<)`)
	flagCluster  = regexp.MustCompile(`^-[A-Za-z]+$`)
	maxScanDepth = 4
)

// part is one quoted piece of a word: the quote character and its content.
type part struct {
	q       byte
	content string
}

// token is a word (op == "") or a shell operator.
type token struct {
	op    string
	text  string
	parts []part
	lead  string // the word's plain prefix before its first quote or backslash (KK-01)
}

// shTokens is gen.py sh_tokens: an ASCII tokenizer, blanks are space and tab, operators newline ; & | ( ) ` and $(.
// It works on bytes; every byte it compares is ASCII, so a multi-byte character goes through as gen.py's code point.
func shTokens(s string) []token {
	var out []token
	var cur strings.Builder
	var parts []part
	inword, hasLead, lead := false, false, ""
	end := func() {
		if inword {
			text := cur.String()
			l := text
			if hasLead {
				l = lead
			}
			out = append(out, token{text: text, parts: parts, lead: l})
		}
		cur.Reset()
		parts, inword, hasLead, lead = nil, false, false, ""
	}
	plainEnd := func() {
		if !hasLead {
			hasLead, lead = true, cur.String()
		}
	}
	i, n := 0, len(s)
	for i < n {
		c := s[i]
		switch {
		case c == ' ' || c == '\t':
			end()
			i++
		case c == '$' && i+1 < n && s[i+1] == '(':
			end()
			out = append(out, token{op: "$("})
			i += 2
		case strings.IndexByte("\n;&|()`", c) >= 0:
			end()
			out = append(out, token{op: string(c)})
			i++
		case c == '\'':
			plainEnd()
			j := strings.IndexByte(s[i+1:], '\'')
			if j < 0 {
				j = n
			} else {
				j += i + 1
			}
			content := s[i+1 : j]
			cur.WriteString(content)
			parts = append(parts, part{'\'', content})
			inword = true
			i = j + 1
		case c == '"':
			plainEnd()
			j := i + 1
			var buf strings.Builder
			for j < n && s[j] != '"' {
				if s[j] == '\\' && j+1 < n && strings.IndexByte("\"\\$`", s[j+1]) >= 0 {
					buf.WriteByte(s[j+1])
					j += 2
				} else {
					buf.WriteByte(s[j])
					j++
				}
			}
			content := buf.String()
			cur.WriteString(content)
			parts = append(parts, part{'"', content})
			inword = true
			i = j + 1
		case c == '\\':
			plainEnd()
			if i+1 < n && s[i+1] == '\n' {
				i += 2
			} else {
				if i+1 < n {
					cur.WriteByte(s[i+1])
				}
				inword = true
				i += 2
			}
		default:
			cur.WriteByte(c)
			inword = true
			i++
		}
	}
	end()
	return out
}

// denial is a refusal from inside the scan (gen.py raises Denied).
type denial string

func tmuxCheck(words []string, tag string) denial {
	i := 0
	for i < len(words) && strings.HasPrefix(words[i], "-") {
		if words[i] != "-u" && words[i] != "-N" {
			return denial("tmux-flag:" + words[i])
		}
		i++
	}
	for {
		if i >= len(words) || words[i] == "" || words[i] == ";" {
			w := ""
			if i < len(words) {
				w = words[i]
			}
			return denial("tmux-verb:" + w)
		}
		verb, sep := words[i], false
		i++
		if strings.HasSuffix(verb, ";") {
			verb, sep = verb[:len(verb)-1], true
		}
		if !rpcTmuxVerbs[verb] {
			return denial("tmux-verb:" + verb)
		}
		var args []string
		for !sep && i < len(words) {
			w := words[i]
			i++
			if strings.HasSuffix(w, ";") {
				sep = true
				w = w[:len(w)-1]
				if w == "" {
					break
				}
			}
			args = append(args, w)
		}
		var clean []string
		for k := 0; k < len(args); { // drop redirections: `2>/dev/null`, `> f`
			if m := redirRe.FindStringIndex(args[k]); m != nil {
				if m[1] == len(args[k]) {
					k += 2
				} else {
					k++
				}
				continue
			}
			clean = append(clean, args[k])
			k++
		}
		for _, a := range clean {
			if flagCluster.MatchString(a) && (strings.Contains(a, "A") || strings.Contains(a, "g")) {
				if strings.Contains(a, "A") {
					return denial("tmux-flag:-" + "A")
				}
				return denial("tmux-flag:-" + "g")
			}
		}
		if verb == "send-keys" {
			if tag != "remote.scroll" || len(clean) != 4 || clean[0] != "-t" || clean[2] != "-X" || !scrollKeys[clean[3]] {
				return denial("tmux-args:send-keys")
			}
		}
		if verb == "refresh-client" {
			for k := 0; k < len(clean); {
				switch {
				case clean[k] == "-t" && k+1 < len(clean):
					k += 2
				case clean[k] == "-S":
					k++
				default:
					return denial("tmux-args:refresh-client")
				}
			}
		}
		if !sep {
			return ""
		}
	}
}

type word struct {
	text  string
	parts []part
	atCmd bool
}

func scan(cmd, tag string, full bool, depth int) denial {
	if depth > maxScanDepth {
		return "depth"
	}
	toks := shTokens(cmd)
	cmdPos, target := true, false
	var simple []word
	for idx := 0; idx <= len(toks); idx++ {
		tok := token{op: "\n"}
		if idx < len(toks) {
			tok = toks[idx]
		}
		if tok.op != "" {
			if len(simple) > 0 {
				if d := checkSimple(simple, tag, full, depth); d != "" {
					return d
				}
			}
			simple = nil
			cmdPos = tok.op != ")"
			target = false
			continue
		}
		if target {
			simple = append(simple, word{tok.text, tok.parts, false})
			target = false
			continue
		}
		if cmdPos {
			// KK-01: a redirection and its target never take the command position (`done <"$F"`, `} >"$F"`)
			if m := redirOpRe.FindStringIndex(tok.lead); m != nil {
				simple = append(simple, word{tok.text, tok.parts, false})
				target = len(tok.parts) == 0 && m[1] == len(tok.text)
				continue
			}
		}
		simple = append(simple, word{tok.text, tok.parts, cmdPos})
		if cmdPos {
			if assignRe.MatchString(tok.text) || keywordsCmd[tok.text] {
				continue
			}
			cmdPos = false
		}
	}
	return ""
}

func baseName(s string) string {
	if i := strings.LastIndexByte(s, '/'); i >= 0 {
		return s[i+1:]
	}
	return s
}

func checkSimple(simple []word, tag string, full bool, depth int) denial {
	words := make([]string, len(simple))
	for k, w := range simple {
		words[k] = w.text
	}
	for k, w := range simple {
		base := baseName(w.text)
		if full && w.atCmd && !assignRe.MatchString(w.text) && !keywordsCmd[w.text] && !keywordsNon[w.text] {
			if strings.ContainsAny(w.text, "$`") {
				return "cmdvar"
			}
			if forbiddenCmdWords[base] {
				return denial("cmd:" + base)
			}
		}
		if base == tmuxWord {
			if d := tmuxCheck(words[k+1:], tag); d != "" {
				return d
			}
		}
		if shellWords[base] {
			for j := k + 1; j < len(simple)-1; j++ {
				if flagCluster.MatchString(words[j]) && strings.Contains(words[j], "c") {
					if d := scan(words[j+1], tag, true, depth+1); d != "" {
						return d
					}
					break
				}
			}
		}
		for _, p := range w.parts {
			if d := scan(p.content, tag, false, depth+1); d != "" {
				return d
			}
		}
	}
	return ""
}

// DenyScan is gen.py deny_scan: "" = allowed, else the rule that refused (vectors 19–23, 38, 39).
func DenyScan(tag, cmd string) string {
	if !rpcTags[tag] {
		return "tag:" + tag
	}
	for _, w := range rpcForbiddenText {
		if strings.Contains(cmd, w) {
			return "text:" + w
		}
	}
	return string(scan(cmd, tag, true, 0))
}
