package term

import (
	_ "embed"
	"encoding/hex"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

func itoa(n int) string { return strconv.Itoa(n) }

// keysTSV is the table of spike K: the bytes of a key in hex, and tmux's name for it; "text" = it goes as text (Alt and a
// printable character: its name would be in the argv), "cut" = not a whole key.
//
//go:embed testdata/keys.tsv
var keysTSV string

var keyNames = func() map[string]string {
	m := map[string]string{}
	for _, l := range strings.Split(strings.TrimSpace(keysTSV), "\n") {
		x, name, _ := strings.Cut(l, "\t")
		if b, err := hex.DecodeString(x); err == nil && name != "text" && name != "cut" {
			m[string(b)] = name
		}
	}
	return m
}()

// op is a piece of input: text, or one key by its name.
type op struct {
	text []byte
	key  string
}

var csiKey = regexp.MustCompile(`^\x1b(?:\[[0-?]*[ -/]*[@-~]|O[@-~])`)

// parseKeys cuts blob into text and named keys, or says why it may not be typed. Only names of the table are used: tmux
// would type an unknown one as text.
func parseKeys(blob []byte) ([]op, string) {
	if !utf8.Valid(blob) {
		return nil, crp.EInUTF8
	}
	var ops []op
	for i := 0; i < len(blob); {
		rest := blob[i:]
		n := 1
		if rest[0] == 0x1b && len(rest) > 1 && rest[1] != 0x1b {
			if m := csiKey.Find(rest); m != nil {
				n = len(m)
			} else if rest[1] == '[' || rest[1] == 'O' {
				return nil, crp.EInUnsupport
			} else {
				_, k := utf8.DecodeRune(rest[1:])
				n = 1 + k
			}
		} else if rest[0] != 0x1b {
			_, n = utf8.DecodeRune(rest)
		}
		key := rest[:n]
		i += n
		if name, ok := keyNames[string(key)]; ok {
			ops = append(ops, op{key: name})
			continue
		}
		r, _ := utf8.DecodeRune([]byte(strings.TrimPrefix(string(key), "\x1b")))
		if n > 1 && key[0] == 0x1b && (key[1] == '[' || key[1] == 'O') || unicode.IsControl(r) {
			return nil, crp.EInUnsupport
		}
		if k := len(ops) - 1; k >= 0 && ops[k].text != nil {
			ops[k].text = append(ops[k].text, key...)
		} else {
			ops = append(ops, op{text: append([]byte(nil), key...)})
		}
	}
	return ops, ""
}

// batch takes from ops what one tmux process may do: one text, then keys; an Escape is always the last one.
func batch(w *tmuxgate.TermWrite, ops []op) (rest []op, full bool) {
	for i, o := range ops {
		if o.text != nil {
			if len(w.Keys) > 0 {
				return ops[i:], true
			}
			w.Text = append(w.Text, o.text...)
			continue
		}
		if len(w.Keys) == tmuxgate.MaxTermKeys {
			return ops[i:], true
		}
		w.Keys = append(w.Keys, o.key)
		if o.key == escape {
			return ops[i+1:], true
		}
	}
	return nil, false
}

const escape = "Escape"

// cleanPaste takes the bracket marks out of a paste, also those that only appear when another one is taken out: with one
// inside, the rest would come as keys. Every byte is written once and taken back at most once.
func cleanPaste(in []byte) []byte {
	out := in[:0]
	for _, c := range in {
		out = append(out, c)
		if n := len(out); c == '~' && n >= 6 {
			if t := string(out[n-6:]); t == "\x1b[200~" || t == "\x1b[201~" {
				out = out[:n-6]
			}
		}
	}
	return out
}

var mouseRe = regexp.MustCompile(`\x1b\[<([0-9]{1,3});([0-9]{1,3});([0-9]{1,3})([Mm])`)

// moved is one move of the mouse with no button down as JediTerm tells it: without the 32 of a move. tmux would take its 3 for
// a button let go; tmuxMouse makes the 35 of it that others send.
var moved = regexp.MustCompile(`\x1b\[<3;`)

func tmuxMouse(blob []byte) []byte { return moved.ReplaceAll(blob, []byte("\x1b[<35;")) }

// parseMouse: only SGR events of the left button and the wheel, without modifiers and inside a pane, and moves with no button
// over the active pane when its program asks for them. click = the active pane may have changed. c nil = the place is not looked at.
func parseMouse(blob []byte, c *tmuxgate.TermClient) (click, ok bool) {
	at := 0
	for _, m := range mouseRe.FindAllSubmatchIndex(blob, -1) {
		if m[0] != at {
			return false, false
		}
		at = m[1]
		b, _ := strconv.Atoi(string(blob[m[2]:m[3]]))
		x, _ := strconv.Atoi(string(blob[m[4]:m[5]]))
		y, _ := strconv.Atoi(string(blob[m[6]:m[7]]))
		press := blob[m[8]] == 'M'
		move := b == 3 || b == 35
		if b != 0 && (!press || b != 32 && b != 64 && b != 65 && !move) || c != nil && !inPane(*c, x-1, y-1, move) {
			return false, false
		}
		click = click || b == 0
	}
	return click, at > 0 && at == len(blob)
}

// inPane: the place is in a pane; move = in the active one, whose program asks for moves.
func inPane(c tmuxgate.TermClient, x, y int, move bool) bool {
	panes := c.Panes
	if move {
		panes = c.Moves
	}
	if c.StatusTop {
		y -= c.StatusRows
	} else if y >= c.Rows-c.StatusRows {
		return false
	}
	if x < 0 || y < 0 || x >= c.Cols {
		return false
	}
	x, y = x+c.OffX, y+c.OffY
	if x >= c.WinCols || y >= c.WinRows {
		return false
	}
	if c.Zoomed {
		return !move || len(panes) > 0
	}
	for _, p := range panes {
		if x >= p[0] && y >= p[1] && x <= p[2] && y <= p[3] {
			return true
		}
	}
	return false
}

// query is a question of tmux to the terminal, by the kind of its reply.
type query struct {
	kind string
	at   time.Time
}

const replyMax = 2 * time.Second

func queryOf(seq []byte) (string, bool) {
	if len(seq) < 3 || seq[0] != 0x1b {
		return "", false
	}
	switch s := string(seq); s {
	case "\x1b[c", "\x1b[0c":
		return "da", true
	case "\x1b[>c", "\x1b[>0c":
		return "da2", true
	case "\x1b[>q", "\x1b[>0q":
		return "version", true
	case "\x1b[6n":
		return "cursor", true
	default:
		if b, ok := strings.CutPrefix(strings.TrimSuffix(strings.TrimSuffix(s, "\x07"), "\x1b\\"), "\x1b]"); ok {
			if c, ok := strings.CutSuffix(b, ";?"); ok && (c == "10" || c == "11" || c == "12" || strings.HasPrefix(c, "4;")) {
				return "color" + c, true
			}
		}
	}
	return "", false
}

var replies = []struct {
	kind string
	re   *regexp.Regexp
}{
	{"da", regexp.MustCompile(`^\x1b\[\?[0-9]{1,3}(?:;[0-9]{1,3}){0,15}c$`)},
	{"da2", regexp.MustCompile(`^\x1b\[>[0-9]{1,5};[0-9]{1,5};[0-9]{1,5}c$`)},
	{"cursor", regexp.MustCompile(`^\x1b\[[0-9]{1,3};[0-9]{1,3}R$`)},
	{"version", regexp.MustCompile(`^\x1bP>\|[ -~]{1,64}\x1b\\$`)},
	{"color", regexp.MustCompile(`^\x1b\](4;(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])|10|11|12);rgb:[0-9a-fA-F]{1,4}/[0-9a-fA-F]{1,4}/[0-9a-fA-F]{1,4}(?:\x07|\x1b\\)$`)},
}

// replyKind is the kind of exactly one whole reply, "" for anything else.
func replyKind(b []byte) string {
	for _, r := range replies {
		if m := r.re.FindSubmatch(b); m != nil && b[len(b)-1] != '\n' {
			if len(m) > 1 {
				return r.kind + string(m[1])
			}
			return r.kind
		}
	}
	return ""
}

// answered: tmux asked for this reply within the last 2 s and has not got it.
func (s *screen) answered(b []byte, now time.Time) bool {
	kind := replyKind(b)
	for i, q := range s.asked {
		if kind != "" && q.kind == kind && now.Sub(q.at) <= replyMax {
			s.asked = append(s.asked[:i:i], s.asked[i+1:]...)
			return true
		}
	}
	live := s.asked[:0]
	for _, q := range s.asked {
		if now.Sub(q.at) <= replyMax {
			live = append(live, q)
		}
	}
	s.asked = live
	return false
}
