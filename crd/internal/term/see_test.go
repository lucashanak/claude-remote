package term

import (
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

const box = see(crp.SeeBox)

type rows string // TIN.saw
type sum string  // the one digit of TIN.sum

// (*conn).in of a few inputs that are written together.
func (c *conn) burst(sid string, more ...func()) string {
	c.b.t.Helper()
	for _, f := range more {
		f()
	}
	time.Sleep(time.Second)
	c.pump()
	return c.take(crp.TINACK, 1)
}

// Without the box nothing goes in, whatever kind of input it is; it is looked for three times.
func TestSeenBoxIsGone(t *testing.T) {
	inBed(t, func(b *bed) {
		for i, tc := range []struct{ k, in string }{{"k", "1"}, {"k", "\r"}, {"k", "\x1b"}, {"k", "a\x1b[A"}, {"p", "text"}} {
			c := b.conn(fmt.Sprint("c", i))
			c.sub("s", 1)
			b.f.set(func() { b.f.noBox, b.f.boxed = 100, nil })
			b.want(tc.in, c.in(tc.k, "s", 1, tc.in, time.Second, box), "1:refused:E_TERM_SEEN")
			b.want("typed", b.f.typed(), "")
			if n := len(b.f.boxed); n != 3 {
				t.Errorf("%q looked for %d times", tc.in, n)
			}
			b.want("behind it", c.in("k", "s", 1, "y", 0), "2:refused:E_TERM_HALT")
			b.f.set(func() { b.f.noBox = 0 })
		}
		c := b.conn("paste")
		c.sub("s", 1)
		b.f.set(func() { b.f.noBox = 100 })
		b.want("three pieces", c.burst("s", func() { c.send("p", "s", 1, "a", "more", box) }, func() { c.send("p", "s", 1, "b", "more", box) },
			func() { c.send("p", "s", 1, "c", box) }), "1-3:refused:E_TERM_SEEN")
		b.want("typed", b.f.typed(), "")
		if b.h.refused["p"] != 4 || b.h.refused["k"] != 9 || b.h.refused["m"] != 0 {
			t.Error("refused by kind", b.h.refused)
		}
	})
}

// A redraw takes the box away for less than the tries last: the key goes in, once.
func TestSeenBoxComesBack(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() { b.f.noBox = 2 })
		at := time.Now()
		b.want("key", c.in("k", "s", 1, "a", 200*time.Millisecond, box), "1:applied")
		b.want("typed", b.f.typed(), "a")
		if len(b.f.boxed) != 3 || time.Since(at) > time.Second {
			t.Error(b.f.boxed)
		}
		// each try is checked like the first
		b.f.set(func() { b.f.noBox = 100 })
		b.want("late", c.in("k", "s", 1, "b", time.Second, box, 30*time.Millisecond), "2:refused:E_IN_EXPIRED")
	})
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() {
			b.f.noBox = 100
			b.f.on = func(s string) {
				if s == "write" {
					b.f.set(func() { b.f.mode = "copy-mode" })
				}
			}
		})
		b.want("copy-mode meanwhile", c.in("k", "s", 1, "b", time.Second, box), "1:refused:E_TERM_SCROLL")
		b.want("typed", b.f.typed(), "")
	})
}

// A new image between two tries: the key was typed over the one before it.
func TestSeenBoxAndANewImage(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.auto = false
		c.take(crp.TOUT, 1)
		for range 40 { // more than it has room for: the image comes once this is ACKed
			b.f.last().out <- []byte(strings.Repeat("x", 8000))
		}
		synctest.Wait()
		c.take(crp.TOUT, 1)
		b.f.set(func() { b.f.noBox = 100 })
		c.send("k", "s", 1, "1", box)
		synctest.Wait()
		c.tab.Ack(crp.Obj{"s": map[string]any{"gen": int64(1), "o": int64(window) + c.o[1]}})
		time.Sleep(time.Second)
		b.want("the key", c.take(crp.TINACK, 1), "1:refused:E_TERM_LOCKED")
		b.want("typed", b.f.typed(), "")
	})
}

// What was typed into the box and what was not never share a write; what shares one shares its refusal.
func TestSeenInputsAreWrittenTogether(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		slow := func() {
			first := true
			b.f.set(func() {
				b.f.on = func(s string) {
					if s == "look" && first {
						first = false
						time.Sleep(50 * time.Millisecond)
					}
				}
			})
		}
		key := func(s string, extra ...any) func() { return func() { c.send("k", "s", 1, s, extra...) } }
		slow()
		b.want("all", c.burst("s", key("a", box), key("b", box), key("c"), key("d", box)), "1-2:applied 3:applied 4:applied")
		if got := strings.Join(b.f.wrote, ","); got != "ab,c,d" {
			t.Error("writes", got)
		}
		b.want("asked", strings.Join(b.f.boxed, ","), "ab,d")
		slow()
		b.f.set(func() { b.f.noBox, b.f.wrote = 100, nil })
		b.want("three", c.burst("s", key("1", box), key("2", box), key("3", box)), "5-7:refused:E_TERM_SEEN")
		b.want("typed", b.f.typed(), "")
	})
}

// The condition holds for every batch of one input: gone behind the first one, the result is not certain.
func TestSeenBoxGoneBehindAPart(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() {
			b.f.on = func(s string) {
				b.f.mu.Lock()
				defer b.f.mu.Unlock()
				if s == "write" && len(b.f.wrote) == 1 {
					b.f.noBox = 100
				}
			}
		})
		b.want("parts", c.in("k", "s", 1, "a\x1b[Ab", time.Second, box), "1:unknown:E_IN_PARTIAL")
		b.want("typed", b.f.typed(), "a Up")
	})
}

// What answers a dialog is alone in its write, and what the user saw goes to tmux as it came.
func TestSeenDialogsAreToldApart(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		first := true
		b.f.set(func() {
			b.f.on = func(s string) {
				if s == "look" && first {
					first = false
					time.Sleep(50 * time.Millisecond)
				}
			}
		})
		key := func(s, saw string, x sum) func() {
			return func() { c.send("k", "s", 1, s, see(crp.SeeDialog), rows(saw), x) }
		}
		b.want("all", c.burst("s", key("1", "make a", "1"), key("2", "make a", "1"), key("3", "make b", "1"), key("4", "make b", "2"),
			func() { c.send("k", "s", 1, "5", see(crp.SeeNone)) }, func() { c.send("k", "s", 1, "6", see(crp.SeePart), rows("make b"), sum("2")) },
			func() { c.send("k", "s", 1, "7", see(crp.SeePart), rows("make b"), sum("2")) }), "1:applied 2:applied 3:applied 4:applied 5:applied 6:applied 7:applied")
		one, two := " "+strings.Repeat("1", 64), " "+strings.Repeat("2", 64)
		b.want("asked", strings.Join(b.f.asked, ","), "dialog make a"+one+",dialog make a"+one+",dialog make b"+one+",dialog make b"+two+",none ,part make b"+two+",part make b"+two)
		if got := strings.Join(b.f.wrote, ","); got != "1,2,3,4,5,6,7" {
			t.Error("two answers in one write", got)
		}
		b.want("a paste", c.in("p", "s", 1, "x", 0, see(crp.SeeDialog), rows("a"), sum("3")), "8:applied")
		b.want("the end of a long one", c.in("k", "s", 1, "a\x1b[Ab", time.Second, see(crp.SeeDialog), rows("a"), sum("3")), "9:applied")
		three := "dialog a " + strings.Repeat("3", 64)
		b.want("asked", strings.Join(b.f.asked[7:], ","), strings.TrimSuffix(strings.Repeat(three+",", len(b.f.asked)-7), ","))
	})
}

// The pieces of a paste are one input, and what the first one says holds for all of it.
func TestSeenPasteGoesByItsFirstPiece(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.want("pieces", c.burst("s", func() { c.send("p", "s", 1, "a", "more", box) }, func() { c.send("p", "s", 1, "b", see(crp.SeeNone)) }), "1-2:applied")
		b.want("asked", strings.Join(b.f.asked, ","), "box ")
		piece := func(blob, saw string, x sum, more ...any) func() {
			return func() { c.send("p", "s", 1, blob, append([]any{see(crp.SeeDialog), rows(saw), x}, more...)...) }
		}
		b.want("two dialogs", c.burst("s", piece("a", "make a", "1", "more"), piece("b", "make b", "2", "more"), piece("c", "make c", "3")), "3-5:applied")
		b.want("asked", strings.Join(b.f.asked[1:], ","), "dialog make a "+strings.Repeat("1", 64))
	})
}

// Behind a part that is in the pane no answer may say that nothing went in, whatever the next look finds.
func TestARetryBehindAPartIsNotCertain(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		n := 0
		b.f.set(func() {
			b.f.on = func(s string) {
				if s != "write" {
					return
				}
				n++
				b.f.set(func() {
					switch n {
					case 2:
						b.f.noBox = 100
					case 3:
						t.Error("written in copy-mode")
					}
					if n == 2 {
						b.f.mode = "copy-mode"
					}
				})
			}
		})
		b.want("parts", c.in("k", "s", 1, "a\x1b[Ab", time.Second, box), "1:unknown:E_IN_PARTIAL")
		b.want("typed", b.f.typed(), "a Up")
	})
}

// An input of several batches whose time runs out between two of them: the first is in the pane. On a loaded box that is how the random
// keys of itest TestTermFuzzKeys got their E_IN_PARTIAL.
func TestAnInputThatExpiresBehindAPart(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() {
			b.f.on = func(s string) {
				if s == "look" {
					time.Sleep(900 * time.Millisecond)
				}
			}
		})
		b.want("parts", c.in("k", "s", 1, "a\x1b[Ab", 6*time.Second, time.Second), "1:unknown:E_IN_PARTIAL")
		b.want("whole", b.f.typed(), "a Up")
	})
}

// Ctrl-C alone never asks for the box, and without see nothing does.
func TestUnseenInputsAskForNothing(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() { b.f.noBox = 100 })
		b.want("ctrl-c", c.in("k", "s", 1, "\x03", 0, box), "1:applied")
		b.want("key", c.in("k", "s", 1, "1", 0), "2:applied")
		b.want("paste", c.in("p", "s", 1, "x", 0), "3:applied")
		if len(b.f.boxed) != 0 {
			t.Error(b.f.boxed)
		}
	})
}

// A move of the mouse is written as tmux knows it, only for a program that asks for moves; its refusal stops nothing.
func TestMovesOfTheMouse(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.want("nobody asks", c.in("m", "s", 1, "\x1b[<35;5;5M", 0), "1:refused:E_IN_UNSUPPORTED")
		if b.h.refused["m"] != 1 || b.h.refused["k"] != 0 {
			t.Error("refused by kind", b.h.refused)
		}
		b.f.set(func() { b.f.moves = true })
		b.want("both forms", c.in("m", "s", 1, "\x1b[<35;5;5M\x1b[<3;6;5M", 0), "2:applied")
		b.want("written", b.f.clients[len(b.f.clients)-1].written, "\x1b[<35;5;5M\x1b[<35;6;5M")
		b.want("a key", c.in("k", "s", 1, "a", 0), "3:applied")
	})
}

// inSeen sends k typed into the box and returns the answer.
func (r *real) inSeen(k, blob string, extra crp.Obj) (st, code string) {
	r.t.Helper()
	r.saw(crp.TOUT, "")
	r.n++
	h := crp.Obj{"sid": "s", "gen": int64(1), "n": r.n, "k": k, "exp": time.Now().Add(5 * time.Second).UnixMilli(), "see": crp.SeeBox}
	for x, v := range extra {
		h[x] = v
	}
	if err := r.tab.Frame(crp.NewFrame(crp.TIN, h, []byte(blob))); err != nil {
		r.t.Fatal(err)
	}
	if extra["more"] != nil {
		return "", ""
	}
	r.until("the answer", func() bool {
		r.saw(crp.TOUT, "")
		r.mu.Lock()
		defer r.mu.Unlock()
		for _, f := range r.got {
			if n, _ := crp.Int(f.Header, "n"); f.Type == crp.TINACK && n >= r.n {
				st, _ = crp.Str(f.Header, "st")
				code, _ = crp.Str(f.Header, "code")
				return true
			}
		}
		return false
	})
	return st, code
}

// renew gets the input going again behind a refusal.
func (r *real) renew() {
	r.t.Helper()
	r.clear()
	if err := r.tab.Frame(crp.NewFrame(crp.TSIZE, crp.Obj{"sid": "s", "gen": int64(1), "cols": int64(80), "rows": int64(24), "renew": true}, nil)); err != nil {
		r.t.Fatal(err)
	}
	r.until("the new image", func() bool { return r.saw(crp.TOUT, "renew:true") && r.saw(crp.TOUT, "painted:true") })
	r.saw(crp.TOUT, "")
}

var sgr = regexp.MustCompile(`\x1b\[[0-9;]*m`)

// claude runs a program in the pane that shows the recorded screens in turn, each for its time, and writes down what it
// reads: "<screen> <ms the screen has stood> <bytes in hex>".
func (r *real) claude(turns string) (log string) {
	r.t.Helper()
	log = filepath.Join(r.root.Dir, "keys")
	if err := os.WriteFile(log, nil, 0o600); err != nil {
		r.t.Fatal(err)
	}
	for _, n := range []string{"empty", "permission"} {
		b, err := os.ReadFile("../input/testdata/screens/" + n + ".txt")
		if err != nil {
			r.t.Fatal(err)
		}
		_, body, _ := strings.Cut(string(b), "\n")
		rows := strings.Split(strings.TrimRight(sgr.ReplaceAllString(body, ""), "\n"), "\n")
		rows = rows[max(0, len(rows)-20):]
		if err := os.WriteFile(filepath.Join(r.root.Dir, n), []byte(strings.Join(rows, "\r\n")), 0o600); err != nil {
			r.t.Fatal(err)
		}
	}
	prog := filepath.Join(r.root.Dir, "tui.py")
	if err := os.WriteFile(prog, []byte(`import os, select, sys, termios, time, tty
d, turns = sys.argv[1], [(x.split(":")[0], float(x.split(":")[1])) for x in sys.argv[2:]]
tty.setraw(0)
log = open(d + "/keys", "a", buffering=1)
i = 0
while True:
    name, last = turns[i % len(turns)]
    i += 1
    os.write(1, b"\x1b[?2026h\x1b[H\x1b[2J" + open(d + "/" + name, "rb").read() + b"\x1b[?2026l")
    at = time.monotonic()
    log.write("%s shown -\n" % name)
    while (left := at + last - time.monotonic()) > 0:
        if select.select([0], [], [], left)[0]:
            log.write("%s %d %s\n" % (name, (time.monotonic() - at) * 1000, os.read(0, 1024).hex()))
`), 0o600); err != nil {
		r.t.Fatal(err)
	}
	r.tmux("respawn-pane", "-k", "-t", "s:", "python3 -I "+prog+" "+r.root.Dir+" "+turns)
	first, _, _ := strings.Cut(turns, ":")
	r.until("the first screen", func() bool { b, _ := os.ReadFile(log); return strings.Contains(string(b), first+" shown") })
	mark := map[string]string{"empty": "❯\u00a0", "permission": "Do you want"}[first]
	r.until("it in tmux", func() bool { return strings.Contains(r.tmux("capture-pane", "-p", "-t", "s:"), mark) })
	return log
}

func typedInto(t *testing.T, log string) (got []string) {
	t.Helper()
	b, err := os.ReadFile(log)
	if err != nil {
		t.Fatal(err)
	}
	for _, l := range strings.Split(strings.TrimSpace(string(b)), "\n") {
		if f := strings.Fields(l); f[1] != "shown" {
			got = append(got, l)
		}
	}
	return got
}

// On a dialog nothing typed into the box arrives, not a byte; without see, and for Ctrl-C, everything does.
func TestRealSeenDialog(t *testing.T) {
	r := newReal(t)
	r.open(80, 24)
	log := r.claude("permission:600")
	for _, x := range [][2]string{{"k", "1"}, {"k", "\r"}, {"k", "\x1b"}, {"p", "text"}} {
		if st, code := r.inSeen(x[0], x[1], nil); st != crp.InRefused || code != crp.ETermSeen {
			t.Errorf("%q: %s %s", x[1], st, code)
		}
		r.renew()
	}
	r.inSeen("p", "a", crp.Obj{"more": true})
	r.inSeen("p", "b", crp.Obj{"more": true})
	if st, code := r.inSeen("p", "c", nil); st != crp.InRefused || code != crp.ETermSeen {
		t.Errorf("three pieces: %s %s", st, code)
	}
	r.renew()
	if got := typedInto(t, log); len(got) != 0 {
		t.Fatal("arrived", got)
	}
	if st, _ := r.inSeen("k", "\x03", nil); st != crp.InApplied {
		t.Error("ctrl-c", st)
	}
	r.in("k", "1")
	r.in("k", "\r")
	r.until("the keys", func() bool { return len(typedInto(t, log)) >= 3 })
	if out := r.tmux("list-buffers"); out != "" {
		t.Error("buffers", out)
	}
	log = r.claude("empty:600")
	if st, code := r.inSeen("k", "1", nil); st != crp.InApplied {
		t.Error("into the box", st, code)
	}
	r.until("the key", func() bool { return len(typedInto(t, log)) == 1 })
}

// A dialog takes the place of the one the user answers, or comes over a shell: the answer does not reach it. That one on the display
// is answered.
func TestRealAnotherDialog(t *testing.T) {
	r := newReal(t)
	r.open(80, 24)
	log := r.claude("permission:600")
	b, err := os.ReadFile(filepath.Join(r.root.Dir, "permission"))
	if err != nil {
		t.Fatal(err)
	}
	shown := strings.ReplaceAll(string(b), "\r", "")
	_, sum := tmuxgate.DialogSum(strings.Split(shown, "\n"))
	saw := "touch srv demo APPROVED\nDo you want to proceed"
	_, other := tmuxgate.DialogSum(strings.Split(strings.ReplaceAll(shown, "APPROVED", "OTHER"), "\n"))
	same := crp.Obj{"see": crp.SeeDialog, "saw": saw, "sum": sum}
	for _, x := range []crp.Obj{{"see": crp.SeeDialog, "saw": saw, "sum": other}, {"see": crp.SeeDialog, "saw": strings.Replace(saw, "APPROVED", "OTHER", 1), "sum": sum},
		{"see": crp.SeeDialog, "saw": saw}, {"see": crp.SeeNone}} {
		if st, code := r.inSeen("k", "1", x); st != crp.InRefused || code != crp.ETermSeen {
			t.Errorf("%v: %s %s", x, st, code)
		}
		r.renew()
	}
	if got := typedInto(t, log); len(got) != 0 {
		t.Fatal("arrived", got)
	}
	if st, code := r.inSeen("k", "1", same); st != crp.InApplied {
		t.Error("the dialog on the display", st, code)
	}
	r.until("the key", func() bool { return len(typedInto(t, log)) == 1 })
}

// Claude draws its screen again and again while it works: typing into the box is not refused for that.
func TestRealSeenTyping(t *testing.T) {
	r := newReal(t)
	r.open(80, 24)
	log := r.claude("empty:0.03 empty:0.02")
	for i := range 60 {
		if st, code := r.inSeen("k", "x", nil); st != crp.InApplied {
			t.Fatal(i, st, code)
		}
		r.clear()
	}
	r.until("every key", func() bool {
		n := 0
		for _, l := range typedInto(t, log) {
			n += len(strings.Fields(l)[2]) / 2
		}
		return n == 60
	})
}

// The box and a dialog take turns: no key typed into the box reaches a dialog that has stood for 50 ms. Before the box was
// asked for in the write itself, half of them did.
func TestRealSeenRace(t *testing.T) {
	r := newReal(t)
	r.open(80, 24)
	log := r.claude("empty:0.09 permission:0.13 empty:0.05 permission:0.24 empty:0.12 permission:0.19")
	n := map[string]int{}
	for range 200 {
		st, code := r.inSeen("k", "1", nil)
		n[st+code]++
		if st != crp.InApplied {
			if code != crp.ETermSeen {
				t.Fatal(st, code)
			}
			r.renew()
		}
		r.clear()
	}
	late := 0
	for _, l := range typedInto(t, log) {
		var scr string
		var ms int
		if _, _ = fmt.Sscan(l, &scr, &ms); scr == "permission" && ms > 50*raceFactor {
			late++
			t.Error("into an old dialog:", l)
		}
	}
	t.Log(n, "late", late)
	if n[crp.InApplied] < 40 || n[crp.InRefused+crp.ETermSeen] < 5 {
		t.Error("the screens did not take turns", n)
	}
}
