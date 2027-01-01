package rpc

import (
	"regexp"
	"strings"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// Feature rpc.cmd (batch B7): what each tag may send, and the exact text of the four writes. The source is
// protocol/crp/golden/gen.py (TAG_RULES, RPC_TEMPLATES); vectors 65-68 hold both, and the golden test compares them.

// TagRule is the rule of one tag.
type TagRule struct {
	Stdin    int  // largest stdin in bytes; an empty blob is no stdin
	Stdout   int  // largest stdout in bytes, over it E_OUTPUT
	Template bool // the command must match a template
	Exp      bool // the header must carry `exp`
	Feature  bool // only on a connection that negotiated crp.FeatRpcCmd
}

// ExpAheadMs is how far ahead of the daemon's clock `exp` may be.
const ExpAheadMs = 20_000

var (
	oldRule  = TagRule{Stdin: 256 << 10, Stdout: 8 << 20}
	readRule = TagRule{Stdout: 128 << 10, Feature: true}
	tagRules = map[string]TagRule{
		"reconcile": oldRule, "git.status": oldRule, "health": oldRule, "redraw": oldRule, "probe.has-session": oldRule,
		"probe.transcript": oldRule, "remote.scroll": oldRule, "flags": oldRule,
		"manifest.read": readRule, "close.state": readRule, "closed.list": readRule, "sess.list": readRule, "pane.probe": readRule,
		"dir.list": readRule, "cmds.list": readRule, "history.list": readRule, "accounts.list": readRule, "omc.status": readRule,
		"claudemd.read": readRule,
		"fav.write":     writeRule(0), "fav.move": writeRule(0), "claudemd.save": writeRule(32 << 10), "logship": writeRule(16 << 10),
	}
)

func writeRule(stdin int) TagRule {
	return TagRule{Stdin: stdin, Stdout: 128 << 10, Template: true, Exp: true, Feature: true}
}

// RuleOf returns the rule of tag; ok is false for a tag outside the allowlist.
func RuleOf(tag string) (r TagRule, ok bool) {
	r, ok = tagRules[tag]
	return r, ok
}

// Refused returns the rule that refuses an RPC (E_DENIED), "" = none. The caller has checked `m`, `size` and `nul`. cmdFeat:
// the connection negotiated crp.FeatRpcCmd; hasExp: the header has `exp`; now: the daemon's clock in ms.
func Refused(tag, cmd string, stdin int, cmdFeat bool, exp int64, hasExp bool, now int64) string {
	r := tagRules[tag]
	if r.Feature && !cmdFeat {
		return "tag:" + tag
	}
	if d := DenyScan(tag, cmd); d != "" {
		return d
	}
	switch {
	case stdin > r.Stdin:
		return "stdin"
	case r.Template && !MatchTemplate(tag, cmd):
		return "template"
	case r.Exp && (!hasExp || exp > now+ExpAheadMs):
		return "exp"
	}
	return ""
}

// Admit is asked under the lock that admits the RPC: how long it may take from now on, or crp.EExpired (nothing was
// started). The end is fixed here, not when the process starts.
func Admit(tag string, ms, exp, now int64) (left int64, code string) {
	if !tagRules[tag].Exp {
		return ms, ""
	}
	if exp <= now {
		return 0, crp.EExpired
	}
	return min(ms, exp-now), ""
}

// templates: a hole is {{NAME}}, every other byte must be the same; a hole that stands twice holds the same text twice.
//
//	Q1 Q2  one single-quoted string, not empty, a quote inside only as '\'' ; no NUL, CR, LF
//	P      Q, or ~/ outside the quotes and Q right behind it; the last part of the path, read without the quotes, is
//	       CLAUDE.md. A quoted ~/ is not the home directory, so it is refused.
//	H1     64 lower-case hex digits; H0 the same or -
//	L      a log file: an install id [A-Za-z0-9._-]{1,64}, not . or .., and .log
var templates = map[string][]string{
	"fav.write": {
		`N={{Q1}}
      D="$HOME/.claude-remote"; mkdir -p "$D" 2>/dev/null; F="$D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "$F" ] || [ -L "$F" ]; then [ -f "$F" ] && [ ! -L "$F" ] && [ -r "$F" ] || exit 1; fi
        T=$(mktemp "$D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "$F" ]; then tr -d '\r' < "$F" | LC_ALL=C grep -aqxF -- "$N"; G=$?; else G=1; fi; [ "$G" -le 1 ] || exit 1
if [ "$G" = 1 ]; then { [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length'; printf '%s\n' "$N"; } | tail -n 500 > "$T" && mv -f "$T" "$F" || exit 1; fi
        ); S=$?; rm -f "$T"; [ "$S" = 0 ] || exit "$S"
        echo __CR_FAV_BEGIN__
        [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length { print "FAV " $0 }'
        exit 0
      ) 9<>"$D/favorites.lock"; R=$?; echo; echo "__CR_FAV__ rc=$R"`,
		`N={{Q1}}
      D="$HOME/.claude-remote"; mkdir -p "$D" 2>/dev/null; F="$D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "$F" ] || [ -L "$F" ]; then [ -f "$F" ] && [ ! -L "$F" ] && [ -r "$F" ] || exit 1; fi
        T=$(mktemp "$D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "$F" ]; then tr -d '\r' < "$F" | LC_ALL=C grep -aqxF -- "$N"; G=$?; else G=1; fi; [ "$G" -le 1 ] || exit 1
if [ "$G" = 0 ]; then tr -d '\r' < "$F" | LC_ALL=C grep -avxF -- "$N" | awk 'length' | tail -n 500 > "$T" && mv -f "$T" "$F" || exit 1; fi
        ); S=$?; rm -f "$T"; [ "$S" = 0 ] || exit "$S"
        echo __CR_FAV_BEGIN__
        [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length { print "FAV " $0 }'
        exit 0
      ) 9<>"$D/favorites.lock"; R=$?; echo; echo "__CR_FAV__ rc=$R"`,
	},
	"fav.move": {
		`O={{Q1}}; N={{Q2}}
      D="$HOME/.claude-remote"; mkdir -p "$D" 2>/dev/null; F="$D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "$F" ] || [ -L "$F" ]; then [ -f "$F" ] && [ ! -L "$F" ] && [ -r "$F" ] || exit 1; fi
        T=$(mktemp "$D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "$F" ]; then tr -d '\r' < "$F" | LC_ALL=C grep -aqxF -- "$O"; G=$?; else G=1; fi; [ "$G" -le 1 ] || exit 1
if [ "$G" = 0 ]; then { tr -d '\r' < "$F" | LC_ALL=C grep -avxF -e "$O" -e "$N"; printf '%s\n' "$N"; } | awk 'length' | tail -n 500 > "$T" && mv -f "$T" "$F" || exit 1; fi
        ); S=$?; rm -f "$T"; [ "$S" = 0 ] || exit "$S"
        echo __CR_FAV_BEGIN__
        [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length { print "FAV " $0 }'
        exit 0
      ) 9<>"$D/favorites.lock"; R=$?; echo; echo "__CR_FAV__ rc=$R"`,
	},
	"claudemd.save": {
		`h() { sha256sum < "$1" | cut -d' ' -f1; }; f=$(readlink -f -- {{P}}) || exit 1; [ ! -e "$f" ] || [ -f "$f" ] || exit 1; t=$(mktemp "$f.XXXXXX") || exit 1; trap 'rm -f -- "$t"' EXIT; if [ -e "$f" ]; then cp -p -- "$f" "$t"; else chmod =rw "$t"; fi || exit 1; cat > "$t" && [ "$(h "$t")" = {{H1}} ] || exit 1; c=-; [ ! -e "$f" ] || c=$(h "$f"); [ "$c" != {{H1}} ] || exit 0; [ "$c" = {{H0}} ] || exit 9; mv -f -- "$t" "$f"`,
	},
	"logship": {
		`D="$HOME/.claude-remote/logs"; mkdir -p "$D"; F="$D/{{L}}"; if [ -f "$F" ] && [ "$(wc -c < "$F")" -gt 41943040 ]; then tail -c 37748736 "$F" | tail -n +2 > "$F.tmp" && mv "$F.tmp" "$F"; fi; cat >> "$F"`,
	},
}

var (
	hole    = regexp.MustCompile(`\{\{([A-Z][0-9]?)\}\}`)
	holeSq  = regexp.MustCompile(`^'[^'\x00\r\n]*'(?:\\''[^'\x00\r\n]*')*`)
	holeHex = regexp.MustCompile(`^[0-9a-f]{64}`)
	holeLog = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}\.log`)
)

// Templates returns the templates of tag (the golden test compares them with vector 66).
func Templates(tag string) []string { return templates[tag] }

// MatchTemplate reports whether every byte of cmd matches one of the tag's templates.
func MatchTemplate(tag, cmd string) bool {
	for _, t := range templates[tag] {
		if matchOne(t, cmd) {
			return true
		}
	}
	return false
}

func matchOne(tpl, cmd string) bool {
	seen := map[string]string{}
	for {
		h := hole.FindStringSubmatchIndex(tpl)
		if h == nil {
			return cmd == tpl
		}
		rest, ok := strings.CutPrefix(cmd, tpl[:h[0]])
		if !ok {
			return false
		}
		name := tpl[h[2]:h[3]]
		n := holeLen(name, rest)
		if n < 0 {
			return false
		}
		if was, again := seen[name]; again && was != rest[:n] {
			return false
		}
		seen[name] = rest[:n]
		tpl, cmd = tpl[h[1]:], rest[n:]
	}
}

// holeLen is the length of the hole name at the start of s, or -1.
func holeLen(name, s string) int {
	re, home := holeSq, ""
	switch {
	case name == "P" && strings.HasPrefix(s, "~/"):
		home = "~/"
	case name == "H0" && strings.HasPrefix(s, "-"):
		return 1
	case name[0] == 'H':
		re = holeHex
	case name == "L":
		re = holeLog
	}
	got := re.FindString(s[len(home):])
	switch {
	case got == "" || got == "..log" || got == "...log" || name[0] == 'Q' && got == "''":
		return -1
	case name == "P":
		path := strings.ReplaceAll(got[1:len(got)-1], `'\''`, `'`)
		if path[strings.LastIndexByte(path, '/')+1:] != "CLAUDE.md" || home == "" && strings.HasPrefix(path, "~/") {
			return -1
		}
	}
	return len(home) + len(got)
}
