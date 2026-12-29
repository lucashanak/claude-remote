package term

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

func show(ops []op) string {
	var s []string
	for _, o := range ops {
		if o.text != nil {
			s = append(s, "'"+string(o.text)+"'")
		} else {
			s = append(s, o.key)
		}
	}
	return strings.Join(s, " ")
}

// The 154 sequences of spike K, and F2, F3, F6-F11 and the other Home and End (TestRealKeys measures them all).
func TestKeyTable(t *testing.T) {
	n := 0
	for _, l := range strings.Split(strings.TrimSpace(keysTSV), "\n") {
		x, name, _ := strings.Cut(l, "\t")
		b, _ := hex.DecodeString(x)
		ops, code := parseKeys(b)
		n++
		switch {
		case name == "cut" && code != crp.EInUnsupport, name == "text" && show(ops) != "'"+string(b)+"'",
			name != "cut" && name != "text" && show(ops) != name:
			t.Errorf("%s %q: %s %s", name, b, show(ops), code)
		}
	}
	if n != 164 {
		t.Fatal(n)
	}
}

func TestParseKeys(t *testing.T) {
	for in, want := range map[string]string{
		"ahoj":             "'ahoj'",
		"žluť\r":           "'žluť' Enter",
		"a\x1b[Bb":         "'a' Down 'b'",
		"\x1b\x1b":         "Escape Escape",
		"x\x1b":            "'x' Escape",
		"\x1bxy":           "'\x1bxy'",
		"C-c Enter":        "'C-c Enter'",
		"\x02d":            "C-b 'd'",
		"\x1b[":            crp.EInUnsupport,
		"a\x1bO":           crp.EInUnsupport,
		"\x1b[200~x":       crp.EInUnsupport,
		"\x1b[<0;1;1M":     crp.EInUnsupport,
		"\x1b[99;99z":      crp.EInUnsupport,
		"\x1b[27;5;99~":    crp.EInUnsupport, // the app sends none of these three
		"\x1b[1;2P":        crp.EInUnsupport,
		"\x1b[1;4A":        crp.EInUnsupport,
		"\x1bOQ\x1b[21~":   "F2 F10",
		"\u0085":           crp.EInUnsupport,
		"\xff":             crp.EInUTF8,
		"a\xc5":            crp.EInUTF8,
		"\x1b[A\x1b[A\x7f": "Up Up BSpace",
	} {
		ops, code := parseKeys([]byte(in))
		if got := show(ops) + code; got != want {
			t.Errorf("%q: %q, want %q", in, got, want)
		}
	}
}

// Vector 58: what the wire calls a whole key.
func TestVectorKeys(t *testing.T) {
	b, err := os.ReadFile(filepath.Join(testenv.RepoRoot(), "protocol/crp/golden/58-term-pty-keys.json"))
	if err != nil {
		t.Fatal(err)
	}
	var v struct {
		Expect struct {
			Keys []struct {
				K, Hex string
				Whole  bool
			}
		}
	}
	if err := json.Unmarshal(b, &v); err != nil || len(v.Expect.Keys) < 20 {
		t.Fatal(err, len(v.Expect.Keys))
	}
	for _, k := range v.Expect.Keys {
		b, _ := hex.DecodeString(k.Hex)
		var ok bool
		switch k.K {
		case "k":
			_, code := parseKeys(b)
			ok = code == ""
		case "m":
			_, ok = parseMouse(b, nil)
		case "r":
			ok = replyKind(b) != ""
		default:
			continue
		}
		if strings.HasPrefix(string(b), "\x1b[27;") {
			ok = !ok // whole on the wire, but not one of the keys the app sends: refused here
		}
		if ok != k.Whole {
			t.Errorf("%s %q: %v", k.K, b, ok)
		}
	}
}

// One process: a text, then keys; an Escape is the last; at most MaxTermKeys.
func TestBatch(t *testing.T) {
	for in, want := range map[string]string{
		"ab\r\r":     "ab|Enter Enter|",
		"\rab":       "|Enter|'ab'",
		"a\x1b\x1bb": "a|Escape|'\x1bb'",
		"\x1b":       "|Escape|",
	} {
		ops, _ := parseKeys([]byte(in))
		var w tmuxgate.TermWrite
		rest, full := batch(&w, ops)
		if got := string(w.Text) + "|" + strings.Join(w.Keys, " ") + "|" + show(rest); got != want || full != (show(rest) != "" || slices.Contains(w.Keys, escape)) {
			t.Errorf("%q: %q full %v", in, got, full)
		}
	}
	ops, _ := parseKeys(bytes.Repeat([]byte("\r"), 1000))
	var w tmuxgate.TermWrite
	if rest, _ := batch(&w, ops); len(w.Keys) != tmuxgate.MaxTermKeys || len(rest) != 1000-tmuxgate.MaxTermKeys {
		t.Fatal(len(w.Keys), len(rest))
	}
}

// No bracket mark is left in a paste, also not one that two others hid; the worst 1 MiB is done at once.
func TestCleanPaste(t *testing.T) {
	const a, z = "\x1b[200~", "\x1b[201~"
	for in, want := range map[string]string{
		"x" + z + "y":                           "xy",
		"\x1b[20" + a + "1~rm":                  "rm",
		"\x1b[" + "\x1b[2" + z + "00~" + "201~": "",
		"\x1b[202~":                             "\x1b[202~",
		"201~":                                  "201~",
	} {
		if got := string(cleanPaste([]byte(in))); got != want {
			t.Errorf("%q: %q", in, got)
		}
	}
	worst := []byte(strings.Repeat("\x1b[20", 1<<20/9) + strings.Repeat("1~", 1<<20/9))
	at := time.Now()
	got := cleanPaste(worst)
	if d := time.Since(at); d > 100*time.Millisecond*raceFactor || bytes.Contains(got, []byte(z)) {
		t.Fatal(d)
	}
}

func TestMouse(t *testing.T) {
	c := tmuxgate.TermClient{Cols: 80, Rows: 24, WinCols: 80, WinRows: 23, StatusRows: 1,
		Panes: [][4]int{{0, 0, 39, 22}, {41, 0, 79, 22}}}
	moves := c
	moves.Moves = c.Panes[1:]
	far := moves
	far.Zoomed = true
	top, zoom := c, c
	top.StatusTop, zoom.Zoomed = true, true
	for _, tc := range []struct {
		in    string
		c     tmuxgate.TermClient
		ok    bool
		click bool
	}{
		{"\x1b[<0;1;1M", c, true, true}, {"\x1b[<0;1;1m", c, true, true}, {"\x1b[<64;5;5M", c, true, false},
		{"\x1b[<65;5;5M\x1b[<65;5;5M", c, true, false}, {"\x1b[<32;5;5M", c, true, false},
		{"\x1b[<2;5;5M", c, false, false}, {"\x1b[<4;5;5M", c, false, false}, {"\x1b[<64;5;5m", c, false, false},
		{"\x1b[<16;5;5M", c, false, false}, {"\x1b[<0;0;1M", c, false, false}, {"\x1b[<0;81;1M", c, false, false},
		{"\x1b[<0;1;24M", c, false, false}, {"\x1b[<0;41;5M", c, false, false}, {"\x1b[<0;41;5M", zoom, true, true},
		{"\x1b[<0;1;1M", top, false, false}, {"\x1b[<0;1;24M", top, true, true},
		{"\x1b[<0;1;1Mx", c, false, false}, {"x\x1b[<0;1;1M", c, false, false}, {"", c, false, false},
		{"\x1b[<0;1;1M\x1b[<0;1;24M", c, false, false},
		{"\x1b[<35;50;5M", moves, true, false}, {"\x1b[<3;50;5M", moves, true, false}, {"\x1b[<3;50;5M\x1b[<0;50;5M", moves, true, true},
		{"\x1b[<35;5;5M", moves, false, false}, {"\x1b[<35;50;5M", c, false, false}, {"\x1b[<35;50;5m", moves, false, false},
		{"\x1b[<3;50;5m", moves, false, false}, {"\x1b[<39;50;5M", moves, false, false}, {"\x1b[<7;50;5M", moves, false, false},
		{"\x1b[<35;5;5M", far, true, false}, {"\x1b[<35;5;5M", zoom, false, false}, {"\x1b[<35;50;24M", far, false, false},
	} {
		click, ok := parseMouse([]byte(tc.in), &tc.c)
		if ok != tc.ok || ok && click != tc.click {
			t.Errorf("%q: %v %v", tc.in, ok, click)
		}
	}
}

// A reply is written once, within 2 s of the question tmux put into the output, and only of its kind.
func TestReplies(t *testing.T) {
	s := newScreen()
	feed(t, s, begin+"\x1b[c\x1b[>c\x1b[>q\x1b]11;?\x1b\\\x1b]4;1;?\x07x"+end)
	for _, r := range []string{"\x1b[?1;2c", "\x1b]11;rgb:0/0/0\x07"} {
		if s.answered([]byte(r), t0) {
			t.Fatalf("%q before the client had the question", r)
		}
	}
	out(s, true)
	for _, r := range []string{"\x1b[?1;2c", "\x1b[>0;276;0c", "\x1bP>|xterm\x1b\\", "\x1b]11;rgb:0/0/0\x07", "\x1b]4;1;rgb:ff/0/0\x1b\\"} {
		if !s.answered([]byte(r), t0.Add(replyMax)) || s.answered([]byte(r), t0) {
			t.Errorf("%q: not exactly once", r)
		}
	}
	feed(t, s, "\x1b[c\x1b]10;?\x07")
	out(s, true)
	for _, r := range []string{"\x1b[?1;2cx", "\x1b[?1;2c\n", "\x1b[1;1R", "\x1b]11;rgb:0/0/0\x07", "\x1b[A", ""} {
		if s.answered([]byte(r), t0) {
			t.Errorf("%q was let through", r)
		}
	}
	if s.answered([]byte("\x1b[?1;2c"), t0.Add(replyMax+1)) {
		t.Error("too late")
	}
}
