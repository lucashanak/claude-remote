package term

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"os"
	"regexp"
	"testing"
	"unicode/utf8"
)

// The fuzzing of what a client or a pane can send into package term (batch B7, 12 §4.1 and §4.3). The rules here are
// written from the text of 12 and vector 58, not from the parsers. The parsers are reached only through fuzzed: a test
// file of the package sets it in its init, so that this file knows none of their names.

// fuzzPart is one step of typing a blob: a text that goes through stdin, or a key by its name in tmux.
type fuzzPart struct {
	Text []byte
	Name string
}

var fuzzed struct {
	Keys  func(blob []byte) (parts []fuzzPart, code string) // TIN k; code "" = typed
	Mouse func(blob []byte, cols, rows int) bool            // TIN m on a client of cols x rows with a status line below
	Reply func(blob []byte) bool                            // TIN r: the shape of one allowed answer, whatever was asked
	Clean func(paste []byte) []byte                         // TIN p without the marks of a bracketed paste
	Cut   func(reads [][]byte) []byte                       // the output of the PTY, read in these pieces, without the marks of sync
}

const noFuzzed = "no provider of term.pty: package term sets no fuzzed."

// vector58 are the examples of both sides.
func vector58(f *testing.F, kind string) (whole, broken [][]byte) {
	b, err := os.ReadFile("../../../protocol/crp/golden/58-term-pty-keys.json")
	if err != nil {
		f.Fatal(err)
	}
	var v struct {
		Expect struct {
			Keys []struct {
				K, Hex string
				Whole  bool
			}
		}
	}
	if err := json.Unmarshal(b, &v); err != nil {
		f.Fatal(err)
	}
	for _, k := range v.Expect.Keys {
		if k.K != kind {
			continue
		}
		x, _ := hex.DecodeString(k.Hex)
		if k.Whole {
			whole = append(whole, x)
		} else {
			broken = append(broken, x)
		}
	}
	if len(whole) == 0 || (len(broken) == 0 && kind != "p") {
		f.Fatalf("vector 58 has no examples of %s", kind)
	}
	return whole, broken
}

var (
	fuzzWhole = regexp.MustCompile(`^(?:[^\x1b]|\x1b\[[0-9;:<=>?]*[ -/]*[@-~]|\x1bO[@-~]|\x1b[^\x1b\[O]|\x1b\x1b?)+$`)
	// a name is a word of tmux with its modifiers; a single character only behind C-, never alone nor behind M- or S-
	fuzzName  = regexp.MustCompile(`^(?:[CMS]-)*(?:C-(?:[a-z@]|\\|\]|\^|_|/|\?)|Space|[A-Z][A-Za-z]*[0-9]{0,2})$`)
	fuzzMouse = regexp.MustCompile(`^(?:\x1b\[<0*(?:0;\d+;\d+[Mm]|(?:32|64|65);\d+;\d+M))+$`)
	fuzzReply = regexp.MustCompile(`^(?:\x1b\[\?\d{1,3}(?:;\d{1,3}){0,15}c|\x1b\[>\d{1,5};\d{1,5};\d{1,5}c|\x1b\[\d{1,3};\d{1,3}R|\x1bP>\|[ -~]{1,64}\x1b\\|` +
		`\x1b\](?:4;(?:\d|[1-9]\d|1\d\d|2[0-4]\d|25[0-5])|10|11|12);rgb:[0-9a-fA-F]{1,4}/[0-9a-fA-F]{1,4}/[0-9a-fA-F]{1,4}(?:\x07|\x1b\\))$`)
	fuzzMark = regexp.MustCompile(`\x1b\[20[01]~`)
	fuzzSync = regexp.MustCompile(`\x1b\[\?2026[hl]`)
)

func FuzzKeys(f *testing.F) {
	if fuzzed.Keys == nil {
		f.Fatal(noFuzzed + "Keys")
	}
	whole, broken := vector58(f, "k")
	for _, b := range append(whole, broken...) {
		f.Add(b)
	}
	for _, b := range broken {
		if _, code := fuzzed.Keys(b); code == "" {
			f.Errorf("%q is typed", b)
		}
	}
	for _, s := range []string{"\x02&y", "a\x1b", "\x1b\x1b\x1b", "-l", ";", "Enter", "\x1b[13;2u", "\x1b;", "é\x1bé"} {
		f.Add([]byte(s))
	}
	f.Fuzz(func(t *testing.T, b []byte) {
		if len(b) == 0 || len(b) > 16384 {
			return
		}
		parts, code := fuzzed.Keys(b)
		switch code {
		case "":
		case "E_IN_UTF8":
			if utf8.Valid(b) {
				t.Fatalf("%q is UTF-8", b)
			}
			return
		case "E_IN_UNSUPPORTED":
			return
		default:
			t.Fatalf("%q: code %s", b, code)
		}
		if !utf8.Valid(b) || !fuzzWhole.Match(b) {
			t.Fatalf("%q is not whole keys and is typed", b)
		}
		var text []byte
		for _, p := range parts {
			if (len(p.Text) > 0) == (p.Name != "") {
				t.Fatalf("%q: part %+v", b, p)
			}
			if p.Name != "" && !fuzzName.MatchString(p.Name) {
				t.Fatalf("%q: name %q", b, p.Name)
			}
			text = append(text, p.Text...)
		}
		// text is printable characters, each with at most one ESC before it, and all of the blob that is printable alone
		for i, r := range string(text) {
			if (r < 0x20 || r == 0x7f) && (r != 0x1b || i+1 >= len(text) || text[i+1] < 0x20 || text[i+1] == 0x7f) {
				t.Fatalf("%q: control character in the text %q", b, text)
			}
		}
		if bytes.IndexByte(b, 0x1b) < 0 {
			want := bytes.Map(func(r rune) rune {
				if r < 0x20 || r == 0x7f {
					return -1
				}
				return r
			}, b)
			if !bytes.Equal(text, want) {
				t.Fatalf("%q: text %q, want %q", b, text, want)
			}
		}
	})
}

func FuzzMouse(f *testing.F) {
	if fuzzed.Mouse == nil {
		f.Fatal(noFuzzed + "Mouse")
	}
	whole, broken := vector58(f, "m")
	for _, b := range append(whole, broken...) {
		f.Add(b)
	}
	for _, b := range whole {
		if !fuzzed.Mouse(b, 80, 24) {
			f.Errorf("%q is refused", b)
		}
	}
	for _, s := range []string{"\x1b[<2;5;6M", "\x1b[<0;5;24M", "\x1b[<0;81;6M", "\x1b[<0;0;1M", "\x1b[<64;5;6m", "\x1b[<0;18446744073709551617;1M"} {
		if fuzzed.Mouse([]byte(s), 80, 24) {
			f.Errorf("%q passes", s)
		}
		f.Add([]byte(s))
	}
	f.Fuzz(func(t *testing.T, b []byte) {
		if fuzzed.Mouse(b, 80, 24) && !fuzzMouse.Match(b) {
			t.Fatalf("%q passes", b)
		}
	})
}

func FuzzReply(f *testing.F) {
	if fuzzed.Reply == nil {
		f.Fatal(noFuzzed + "Reply")
	}
	whole, broken := vector58(f, "r")
	for _, b := range append(whole, broken...) {
		f.Add(b)
	}
	f.Fuzz(func(t *testing.T, b []byte) {
		if got, want := fuzzed.Reply(b), fuzzReply.Match(b); got != want {
			t.Fatalf("%q: %v, want %v", b, got, want)
		}
	})
}

func FuzzClean(f *testing.F) {
	if fuzzed.Clean == nil {
		f.Fatal(noFuzzed + "Clean")
	}
	for _, s := range []string{"a\x1b[201~b", "\x1b[20\x1b[201~1~", "\x1b[2\x1b[20\x1b[200~1~01~", "\x1b[202~", "čau\r"} {
		f.Add([]byte(s))
	}
	f.Fuzz(func(t *testing.T, b []byte) {
		out := fuzzed.Clean(bytes.Clone(b))
		if fuzzMark.Match(out) {
			t.Fatalf("%q keeps a mark: %q", b, out)
		}
		if !fuzzMark.Match(b) && !bytes.Equal(out, b) {
			t.Fatalf("%q without a mark became %q", b, out)
		}
		i := 0 // out is b with something left out
		for _, c := range b {
			if i < len(out) && out[i] == c {
				i++
			}
		}
		if i != len(out) || (len(b)-len(out))%6 != 0 {
			t.Fatalf("%q became %q", b, out)
		}
	})
}

// FuzzCut: however the reads cut the output of a tmux client, the marks go and every other byte stays, in order.
func FuzzCut(f *testing.F) {
	if fuzzed.Cut == nil {
		f.Fatal(noFuzzed + "Cut")
	}
	for cut := range 24 {
		f.Add([]byte("a\x1b[?2026hž\x1b[1;1Hx\x1b[?2026l\x1b[mb"), uint8(cut), uint8(1))
	}
	f.Add([]byte("\x1b[?2026\x1b[?2026h"), uint8(3), uint8(2))
	f.Add([]byte("\x1b]0;\x1b[?2026l\x07x"), uint8(5), uint8(5))
	f.Fuzz(func(t *testing.T, b []byte, first, step uint8) {
		if len(b) > 4096 || bytes.ContainsAny(b, "\x18\x1a\u009b\u0090") || bytes.Contains(b, []byte("\x1b]")) || bytes.Contains(b, []byte("\x1bP")) ||
			bytes.Contains(b, []byte("\x1b_")) || bytes.Contains(b, []byte("\x1b^")) || bytes.Contains(b, []byte("\x1bX")) {
			return // a mark inside a string is no mark; TestTermForgedMarks has the real tmux for it
		}
		for i := range b { // tmux writes no sequence broken by another ESC or a control character
			if b[i] == 0x1b && !fuzzSeq.Match(b[i:]) {
				return
			}
		}
		b = append(b, "KONEC"...)
		var reads [][]byte
		for i, n := 0, int(first); i < len(b); n = int(step) {
			k := min(max(n, 1), len(b)-i)
			reads = append(reads, bytes.Clone(b[i:i+k]))
			i += k
		}
		if got, want := fuzzed.Cut(reads), fuzzSync.ReplaceAll(b, nil); !bytes.Equal(got, want) {
			t.Fatalf("%q in reads of %d, %d: %q, want %q", b, first, step, got, want)
		}
	})
}

var fuzzSeq = regexp.MustCompile(`^\x1b(?:\[[0-?]*[ -/]*[@-~]|[ -/]+[0-~]|[0-Z\\-~])`)
