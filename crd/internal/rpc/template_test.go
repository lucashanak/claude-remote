package rpc

import (
	"strings"
	"testing"
)

const (
	hexA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	hexB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
)

var goodHoles = map[string][]string{
	"{{Q1}}": {"'claude-server-a'", `'it'\''s'`, `''\'''`, "'$(id);`id`\\'", "'ölo\t'"},
	"{{Q2}}": {"'claude-server-b'", `'\'`},
	"{{P}}":  {"~/'x/CLAUDE.md'", "'/home/x/CLAUDE.md'", "'CLAUDE.md'", `~/'it'\''s/CLAUDE.md'`, "'x~/CLAUDE.md'"},
	"{{H1}}": {hexA}, "{{H0}}": {hexB, "-", hexA},
	"{{L}}": {"android-706cbd7b.log", "a.log", "a.log.log", "....log", "-.log", strings.Repeat("a", 64) + ".log"},
}

var badHoles = map[string][]string{
	"{{Q1}}": {"", "''", "a", "'a", "'a'b", "'a''b'", `"a"`, "$(id)", "'a\nb'", "'a\rb'", "'a\x00b'", `'a'\''b`, `'a'\'''\''`, "'a'\\''\n'", "~/'a'"},
	"{{Q2}}": {"''", "'a'; true"},
	"{{P}}": {"", "'/x/a.md'", "'/x/CLAUDE.md/'", "'/x/XCLAUDE.md'", `'/x/'\''CLAUDE.md'`, "'~/x/CLAUDE.md'", "~'/CLAUDE.md'", "~/~/'CLAUDE.md'",
		"~/CLAUDE.md", "'/x\n/CLAUDE.md'", "'/x/claude.md'", "~/", "'/x/CLAUDE.md'/../y", "~root/'CLAUDE.md'"},
	"{{H1}}": {"", "-", hexA[1:], hexA + "a", strings.ToUpper(hexA), "'" + hexA + "'"},
	"{{H0}}": {"", "--", "-" + hexB, hexB[1:], hexB + "b"},
	"{{L}}":  {"", ".log", "..log", "...log", "a", "a.logx", "../a.log", "a/b.log", "a b.log", "$(id).log", "ö.log", strings.Repeat("a", 65) + ".log"},
}

func fillHoles(tpl string, with map[string]string) string {
	for h, vs := range goodHoles {
		v := vs[0]
		if w, ok := with[h]; ok {
			v = w
		}
		tpl = strings.ReplaceAll(tpl, h, v)
	}
	return tpl
}

// Every hole of every template with each good and each bad content, and every single byte outside the holes changed,
// dropped or doubled.
func TestTemplateMatchesEveryByte(t *testing.T) {
	for tag, tpls := range templates {
		for _, tpl := range tpls {
			for h := range goodHoles {
				if !strings.Contains(tpl, h) {
					continue
				}
				for _, v := range goodHoles[h] {
					if c := fillHoles(tpl, map[string]string{h: v}); !MatchTemplate(tag, c) {
						t.Errorf("%s: %s = %q refused", tag, h, v)
					}
				}
				for _, v := range badHoles[h] {
					if c := fillHoles(tpl, map[string]string{h: v}); MatchTemplate(tag, c) {
						t.Errorf("%s: %s = %q allowed", tag, h, v)
					}
				}
			}
			var in []bool // of fillHoles(tpl): the byte belongs to a hole
			for rest := tpl; rest != ""; {
				if m := hole.FindString(rest); m != "" && strings.HasPrefix(rest, m) {
					in = append(in, make([]bool, len(goodHoles[m][0]))...)
					for i := len(in) - len(goodHoles[m][0]); i < len(in); i++ {
						in[i] = true
					}
					rest = rest[len(m):]
					continue
				}
				in, rest = append(in, false), rest[1:]
			}
			c := fillHoles(tpl, nil)
			if len(c) != len(in) {
				t.Fatalf("%s: %d bytes, map %d", tag, len(c), len(in))
			}
			for i := range c {
				if in[i] {
					continue
				}
				for _, m := range []string{c[:i] + "\x01" + c[i+1:], c[:i] + c[i+1:], c[:i] + "\x01" + c[i:]} {
					if MatchTemplate(tag, m) {
						t.Fatalf("%s: byte %d %q is not compared", tag, i, c[i])
					}
				}
			}
			for _, m := range []string{c + "\n", c + "; true", " " + c, "true; " + c, c[:len(c)-1], ""} {
				if MatchTemplate(tag, m) {
					t.Errorf("%s: %q allowed", tag, m)
				}
			}
		}
	}
}

// A repeated hole holds one text: the new hash of claudemd.save stands twice, and only one of the two may not change.
func TestRepeatedHoleHoldsOneText(t *testing.T) {
	tpl := templates["claudemd.save"][0]
	if strings.Count(tpl, "{{H1}}") != 2 {
		t.Fatal("the new hash does not stand twice")
	}
	if MatchTemplate("claudemd.save", fillHoles(strings.Replace(tpl, "{{H1}}", hexB, 1), nil)) {
		t.Error("two different new hashes allowed")
	}
}

func TestTagRulesCoverTheAllowlist(t *testing.T) {
	if len(tagRules) != len(rpcTags) {
		t.Errorf("%d rules, %d tags", len(tagRules), len(rpcTags))
	}
	for tag := range rpcTags {
		r, ok := RuleOf(tag)
		if !ok {
			t.Errorf("%s has no rule", tag)
		}
		if r.Template != (len(templates[tag]) > 0) || r.Template != r.Exp || r.Template && !r.Feature {
			t.Errorf("%s: %+v", tag, r)
		}
	}
	if _, ok := RuleOf("usage"); ok {
		t.Error("an unknown tag has a rule")
	}
}

// The order of the checks (batch 3, chapter 3): the feature, deny_scan, stdin, template, exp.
func TestRefusedOrder(t *testing.T) {
	good := fillHoles(templates["fav.write"][0], nil)
	const now = 1_000_000
	for _, c := range []struct {
		tag, cmd string
		stdin    int
		feat     bool
		exp      int64
		hasExp   bool
		want     string
	}{
		{"fav.write", good, 0, true, now + 5000, true, ""},
		{"fav.write", good, 0, false, now + 5000, true, "tag:fav.write"},
		{"logship", "eval x", 9, false, 0, false, "tag:logship"},
		{"fav.write", "eval x", 9, true, 0, false, "cmd:eval"},
		{"fav.write", "true", 9, true, 0, false, "stdin"},
		{"fav.write", "true", 0, true, 0, false, "template"},
		{"fav.write", good, 0, true, 0, false, "exp"},
		{"fav.write", good, 0, true, now + ExpAheadMs, true, ""},
		{"fav.write", good, 0, true, now + ExpAheadMs + 1, true, "exp"},
		{"fav.write", good, 0, true, now - 5, true, ""}, // E_EXPIRED is Admit's
		{"usage", "true", 0, true, 0, false, "tag:usage"},
		{"health", "echo pong", 256 << 10, false, 0, false, ""},
		{"health", "echo pong", 256<<10 + 1, false, 0, false, "stdin"},
	} {
		if got := Refused(c.tag, c.cmd, c.stdin, c.feat, c.exp, c.hasExp, now); got != c.want {
			t.Errorf("%+v: %q", c, got)
		}
	}
}
