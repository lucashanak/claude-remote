package itest

import (
	"bytes"
	"fmt"
	"math/rand/v2"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// AC-1: no key is a command of tmux. kill-window on the only window ends the session, so the count of sessions shows it.
func TestTermKeysAreNoTmuxCommands(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	testenv.NewTmuxSession(t, g.sock, "claude-server-b")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 120, 40)
	before, want := g.sessions(), ""
	check := func(what string) {
		t.Helper()
		p.got(want)
		if now := g.sessions(); now != before {
			t.Fatalf("%s: sessions\n%s\nwere\n%s", what, now, before)
		}
		if o := g.own(); o.table != "root" || o.session != "claude-server-a" {
			t.Fatalf("%s: client %+v", what, o)
		}
	}
	for _, s := range []string{"\x02)", "\x02:kill-window\r", "\x02d", "\x02&y", "abc\x02)def\x02&y"} {
		a.want(a.keys(s), "applied")
		want += s
		check(fmt.Sprintf("%q in one input", s))
		for _, b := range s {
			a.want(a.keys(string(b)), "applied")
		}
		want += s
		check(fmt.Sprintf("%q key by key", s))
	}
	wake := g.freeze()
	n := a.keys("\x02&y")
	time.Sleep(80 * time.Millisecond)
	wake()
	a.want(n, "applied")
	want += "\x02&y"
	check("after 80 ms of a stopped server")
	testenv.TmuxConf(t, g.sock, "set -g prefix C-a", "bind-key -n C-x kill-window", "bind-key -n F5 kill-window", "bind-key -n x kill-window")
	a.want(a.keys("\x01&y\x18x\x1b[15~"), "applied")
	want += "\x01&y\x18x\x1b[15~"
	check("with another prefix and bindings without one")
}

// AC-1: what an open menu or popup of our client does with keys and clicks. Whether crd can see one is open (12 §9):
// either the keys come to the pane or they are refused, but nothing in the menu runs.
func TestTermMenuAndPopup(t *testing.T) {
	for name, open := range map[string]string{
		"menu":  "display-menu -c %s -x 0 -y 5 kill k kill-window kill2 y kill-window",
		"popup": "display-popup -c %s -E 'sleep 3600'",
	} {
		t.Run(name, func(t *testing.T) {
			g := newTermRig(t)
			testenv.TmuxConf(t, g.sock, "set -g mouse on")
			p := g.pane("claude-server-a", "")
			a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
			before, seen := g.sessions(), len(a.output())
			g.tmux(t, "run-shell", "-b", "tmux -S "+g.sock+" "+strings.ReplaceAll(fmt.Sprintf(open, g.own().tty), "'", "\""))
			a.wait(5*time.Second, "the overlay on the client", func() bool { return len(a.out) > seen+20 })
			for _, s := range []string{"y", "k", "\r"} {
				n := a.keys(s)
				if got := a.result(n); got != "applied" && got != "refused:"+crp.EPaneMode && got != "refused:"+crp.ETermHalt {
					t.Fatal(got)
				}
			}
			for y := 5; y < 10; y++ {
				a.result(a.mouse(fmt.Sprintf("\x1b[<0;3;%dM\x1b[<0;3;%dm", y, y)))
			}
			time.Sleep(300 * time.Millisecond)
			if now := g.sessions(); now != before {
				t.Fatalf("sessions\n%s\nwere\n%s", now, before)
			}
			if raw := p.raw(); raw != "" && raw != "yk\r" {
				t.Fatalf("the pane got %q", raw)
			}
		})
	}
}

// AC-1, 4.3 m: only SGR reports of the left button and the wheel inside the panes pass, whole or not at all, and none
// when the mouse bindings are not those of tmux.
func TestTermMouse(t *testing.T) {
	g := newTermRig(t)
	testenv.TmuxConf(t, g.sock, "set -g mouse on")
	p := g.pane("claude-server-a", "")
	p.print("\x1b[?1000h\x1b[?1006h")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	waitFor(t, 5*time.Second, "the mouse of the pane", func() bool {
		return g.tmux(t, "display-message", "-p", "-t", "=claude-server-a:", "#{mouse_sgr_flag}") == "1"
	})
	click := "\x1b[<0;5;6M\x1b[<0;5;6m"
	a.want(a.mouse(click), "applied")
	p.got(click)
	for _, s := range []string{"\x1b[<2;5;6M", "\x1b[<1;5;6M", "\x1b[<4;5;6M", "\x1b[<16;5;6M", "\x1b[<0;5;24M", "\x1b[<0;81;6M", "\x1b[<0;0;6M",
		"\x1b[<64;5;24M", click + "\x1b[<2;5;6M", click + "x", "\x1b[M !!", "\x02d"} {
		a.want(a.mouse(s), "refused:"+crp.EInUnsupport)
	}
	p.got(click)
	a.want(a.keys("k"), "applied") // a refused m does not stop the input
	before := g.sessions()
	for _, b := range []string{"MouseDown1Pane", "DoubleClick1Pane", "WheelUpPane"} {
		testenv.TmuxConf(t, g.sock, "bind-key -n "+b+" kill-window")
		time.Sleep(1200 * time.Millisecond) // known for at most 1 s
		for _, s := range []string{click, click + click, "\x1b[<64;5;6M"} {
			a.want(a.mouse(s), "refused:"+crp.EInUnsupport)
		}
		if now := g.sessions(); now != before {
			t.Fatalf("%s: sessions\n%s", b, now)
		}
		testenv.TmuxConf(t, g.sock, "unbind-key -n "+b)
		time.Sleep(1200 * time.Millisecond)
		a.want(a.mouse(click), "refused:"+crp.EInUnsupport) // a missing binding is not the default either
	}
	p.got(click + "k")
}

var termReplyRe = regexp.MustCompile(`^(\x1b\[\?\d{1,3}(;\d{1,3}){0,15}c|\x1b\[>\d{1,5};\d{1,5};\d{1,5}c|\x1b\[\d{1,3};\d{1,3}R|\x1bP>\|[ -~]{1,64}\x1b\\|` +
	`\x1b\](4;(\d|[1-9]\d|1\d\d|2[0-4]\d|25[0-5])|10|11|12);rgb:[0-9a-fA-F]{1,4}/[0-9a-fA-F]{1,4}/[0-9a-fA-F]{1,4}(\x07|\x1b\\))$`)

// AC-1: random r and m against a real tmux: the pane reads nothing, the sessions stay, the client is in no key table.
func TestTermFuzzRepliesAndMouse(t *testing.T) {
	g := newTermRig(t)
	testenv.TmuxConf(t, g.sock, "set -g mouse on")
	p := g.pane("claude-server-a", "")
	testenv.NewTmuxSession(t, g.sock, "claude-server-b")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	before := g.sessions()
	seed := uint64(time.Now().UnixNano())
	t.Logf("seed %d", seed)
	rnd := rand.New(rand.NewPCG(seed, 1))
	atoms := []string{"\x1b[?6c", "\x1b[>0;276;0c", "\x1b[4;5R", "\x1bP>|x\x1b\\", "\x1b]11;rgb:1/2/3\x07", "\x1b]52;c;eA==\x07", "\x1b]4;256;rgb:1/1/1\x07",
		"\x1b[<0;5;6M", "\x1b[<0;5;6m", "\x1b[<2;5;6M", "\x1b[<0;5;24M", "\x02&", "y", "\x02", "d", "\r", ":", "\x1b", "\x1b[", ";", "c", "\x1b\\", "\x07", "9"}
	n := scaled(2000, 100000)
	for i := range n {
		s := ""
		for range 1 + rnd.IntN(3) {
			s += atoms[rnd.IntN(len(atoms))]
		}
		k := []string{"r", "m"}[rnd.IntN(2)]
		id := a.tin(k, s, false, 5*time.Second)
		if i%200 == 199 || i == n-1 {
			a.result(id)
		}
		if k == "r" && !termReplyRe.MatchString(s) && rnd.IntN(20) == 0 {
			a.want(id, "refused:"+crp.EInUnsupport)
		}
	}
	p.empty()
	if now := g.sessions(); now != before {
		t.Fatalf("sessions\n%s\nwere\n%s", now, before)
	}
	if o := g.own(); o.table != "root" || o.session != "claude-server-a" {
		t.Fatalf("client %+v", o)
	}
}

// AC-1: random whole keys arrive byte for byte, in order.
func TestTermFuzzKeys(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	before := g.sessions()
	seed := uint64(time.Now().UnixNano())
	t.Logf("seed %d", seed)
	rnd := rand.New(rand.NewPCG(seed, 2))
	keys := []string{"\x02", "&", "y", ")", ":", "d", ";", "#", "'", "\"", "$", "\\", "ž", "👍", "漢", "a", "Z", " ", "\r", "\t", "\x7f", "\x00", "\x01", "\x04",
		"\x1a", "\x1c", "\x1f", "\x1b[A", "\x1b[D", "\x1b[3~", "\x1b[5~", "\x1b[15~", "\x1b[1;5C", "\x1bb", "\x1bž", "\x1b\r"}
	n := scaled(300, 20000) // several processes of tmux an input: 100 000 would take hours
	want, at := strings.Builder{}, map[int64]time.Time{}
	for i := range n {
		s := ""
		for range 1 + rnd.IntN(6) {
			s += keys[rnd.IntN(len(keys))]
		}
		want.WriteString(s)
		id := a.keys(s)
		at[id] = time.Now()
		if i%4 == 3 || i == n-1 { // few on the way: a key waits 5 s at most, and one of several batches that runs out of them is unknown:E_IN_PARTIAL
			a.result(id)
			a.see(func() {
				for k := id - 3; k <= id; k++ {
					if st := a.res[k]; k > 0 && st != "applied" {
						t.Fatalf("TIN %d: %s, sent %v ago", k, st, time.Since(at[k]))
					}
				}
			})
		}
	}
	p.got(want.String())
	if now := g.sessions(); now != before {
		t.Fatalf("sessions\n%s\nwere\n%s", now, before)
	}
}

// 4.3 names: arrows follow the mode of the pane, a sequence nobody knows is refused and never typed as text.
func TestTermKeyNames(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	p.print("\x1b[?1h")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	waitFor(t, 5*time.Second, "application cursor keys", func() bool {
		return g.tmux(t, "display-message", "-p", "-t", "=claude-server-a:", "#{keypad_cursor_flag}") == "1"
	})
	a.want(a.keys("\x1b[A\x1bOB"), "applied")
	p.got("\x1bOA\x1bOB")
	for _, bad := range []string{"\x1b[99;99X", "a\x1b[1;99Q"} {
		a.want(a.keys(bad), "refused:"+crp.EInUnsupport)
		a.renew()
	}
	a.want(a.keys("\xc5"), "refused:"+crp.EInUTF8, "refused:"+crp.EInUnsupport)
	p.got("\x1bOA\x1bOB")
}

// AC-3: every numbered key arrives once or not at all, in order; the acknowledged ones all did; nothing comes later.
func TestTermNothingTwiceNothingLate(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	want := 0
	for round := range scaled(4, 40) {
		c := g.dialAtt("android-1", link1, int64(round+1))
		a := c.open("claude-server-a", 80, 24)
		base := strings.Count(p.raw(), ";")
		for i := range 120 {
			a.keys(fmt.Sprintf("%d.%d;", round, i))
		}
		time.Sleep(time.Duration(20+round*45) * time.Millisecond)
		c.nc.Close()
		applied := 0
		a.wait(5*time.Second, "the closed connection", func() bool {
			applied = 0
			for _, st := range a.res {
				if st == "applied" {
					applied++
				}
			}
			return c.gone
		})
		last := -1
		waitFor(t, 6*time.Second, "the running write to end", func() bool {
			n := strings.Count(p.raw(), ";")
			same := n == last
			last = n
			if !same {
				time.Sleep(700 * time.Millisecond)
			}
			return same
		})
		got := strings.FieldsFunc(p.raw(), func(r rune) bool { return r == ';' })[base:]
		if len(got) < applied {
			t.Fatalf("round %d: %d keys applied, the pane has %d", round, applied, len(got))
		}
		for i, s := range got {
			if s != fmt.Sprintf("%d.%d", round, i) {
				t.Fatalf("round %d: key %d is %q", round, i, s)
			}
		}
		want += len(got)
	}
	if want == 0 {
		t.Fatal("no key came: the test shows nothing")
	}
	g.dialAtt("android-1", link1, 1000).open("claude-server-a", 80, 24)
	time.Sleep(500 * time.Millisecond)
	if n := strings.Count(p.raw(), ";"); n != want {
		t.Fatalf("%d keys after the return, %d before", n, want)
	}
}

// AC-3: the same TIN twice, or one left out, ends the connection; it is written once.
func TestTermInputNumbers(t *testing.T) {
	for name, n := range map[string]int64{"again": 1, "left out": 3} {
		t.Run(name, func(t *testing.T) {
			g := newTermRig(t)
			p := g.pane("claude-server-a", "")
			c := g.dial("android-1", link1)
			a := c.open("claude-server-a", 80, 24)
			a.want(a.keys("x"), "applied")
			a.tinN(n, "k", "x", false, 5*time.Second)
			c.wantBye(crp.EProto)
			p.got("x")
		})
	}
}

// AC-3: a TIN right before UNSUB is answered; one whose time is over is refused and not written.
func TestTermUnsubAndExpiry(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	n := a.keys("x")
	a.unsub()
	got := a.result(n)
	if want := map[string]string{"applied": "x", "refused:" + crp.ETermGen: ""}; got != "applied" && got != "refused:"+crp.ETermGen {
		t.Fatal(got)
	} else {
		p.got(want[got])
	}
	waitFor(t, 3*time.Second, "the client to go", func() bool { return g.ownCount() == 0 })
	b, was := c.open("claude-server-a", 80, 24), p.raw()
	a.see(func() { a.n++ })
	a.tinN(a.n, "k", "stare", false, 5*time.Second)
	a.want(a.n, "refused:"+crp.ETermGen)
	b.want(b.tin("k", "pozde", false, -time.Second), "refused:"+crp.EInExpired)
	p.got(was)
}

func (g *tgen) see(f func()) { g.c.see(f) }

// AC-13 and AC-4: before `attached` and before the ACK of the image nothing is written nor kept, however long it takes.
func TestTermLockedUntilTheImageIsSeen(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.sub("claude-server-a", 80, 24, manual)
	a.want(a.keys("brzy"), "refused:"+crp.ETermLocked)
	a.painted(1, 5*time.Second)
	a.want(a.keys("\r"), "refused:"+crp.ETermHalt, "refused:"+crp.ETermLocked)
	b := c.sub("claude-server-a", 80, 24, manual)
	b.painted(1, 5*time.Second)
	time.Sleep(2500 * time.Millisecond)                         // no time opens it
	b.want(b.mouse("\x1b[<0;5;6M"), "refused:"+crp.ETermLocked) // m does not stop the input
	b.want(b.keys("\x03"), "refused:"+crp.ETermLocked)          // AC-4d: not before the first ACK
	b.want(b.keys("x"), "refused:"+crp.ETermHalt)
	p.empty()
	b.renew()
	b.want(b.keys("x"), "applied")
	p.got("x")
}

// AC-4: `redraw` closes the input until its image is ACKed; an older ACK does not open it. AC-4d: Ctrl-C alone passes.
func TestTermLockedByARedraw(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24, manual)
	im := a.redraw()
	a.see(func() { a.ackLocked(im.start) })
	a.want(a.keys("\x03"), "applied")
	p.got("\x03")
	a.want(a.mouse("\x1b[<0;5;6M"), "refused:"+crp.ETermLocked)
	a.want(a.keys("\r"), "refused:"+crp.ETermLocked)
	a.want(a.keys("\x03"), "applied") // passes the stop as well, and does not end it
	a.ack()
	for _, s := range []string{"x", "\x1b", "\x03\x03", "\x03a"} {
		a.want(a.keys(s), "refused:"+crp.ETermHalt)
	}
	p.got("\x03\x03")
	a.renew()
	a.want(a.keys("x"), "applied")
	p.got("\x03\x03x")
}

// AC-4b: behind every hole nothing is written until renew, its image and the ACK; another image does not do.
func TestTermNothingBehindAHole(t *testing.T) {
	big := strings.Repeat("y", 1<<20+1)
	for _, h := range []struct {
		name string
		want []string
		make func(g *termRig, a *tgen) int64
		undo func(g *termRig)
		pane *regexp.Regexp // what may have come to the pane
	}{
		{"scroll", []string{"refused:" + crp.ETermScroll}, func(g *termRig, a *tgen) int64 {
			g.tmux(g.t, "copy-mode", "-t", "=claude-server-a:")
			return a.keys("x")
		}, nil, nil},
		{"clock", []string{"refused:" + crp.EPaneMode}, func(g *termRig, a *tgen) int64 {
			g.tmux(g.t, "clock-mode", "-t", "=claude-server-a:")
			return a.keys("x")
		}, func(g *termRig) { g.tmux(g.t, "copy-mode", "-q", "-t", "=claude-server-a:") }, nil},
		{"tree", []string{"refused:" + crp.EPaneMode}, func(g *termRig, a *tgen) int64 {
			g.tmux(g.t, "choose-tree", "-t", "=claude-server-a:")
			return a.keys("x")
		}, func(g *termRig) { g.tmux(g.t, "copy-mode", "-q", "-t", "=claude-server-a:") }, nil},
		{"synchronized", []string{"refused:" + crp.ETermPane}, func(g *termRig, a *tgen) int64 {
			testenv.TmuxConf(g.t, g.sock, "set -w -t =claude-server-a: synchronize-panes on")
			return a.keys("x")
		}, func(g *termRig) { testenv.TmuxConf(g.t, g.sock, "set -w -t =claude-server-a: synchronize-panes off") }, nil},
		{"no input", []string{"refused:" + crp.ETermPane}, func(g *termRig, a *tgen) int64 {
			g.tmux(g.t, "select-pane", "-d", "-t", "=claude-server-a:")
			return a.keys("x")
		}, func(g *termRig) { g.tmux(g.t, "select-pane", "-e", "-t", "=claude-server-a:") }, nil},
		{"expired", []string{"refused:" + crp.EInExpired}, func(g *termRig, a *tgen) int64 { return a.tin("k", "x", false, -time.Second) }, nil, nil},
		{"unknown key", []string{"refused:" + crp.EInUnsupport}, func(g *termRig, a *tgen) int64 { return a.keys("x\x1b[99;99X") }, nil, nil},
		{"utf8", []string{"refused:" + crp.EInUTF8}, func(g *termRig, a *tgen) int64 { return a.keys("x\xff") }, nil, nil},
		{"paste size", []string{"refused:" + crp.EInSize}, func(g *termRig, a *tgen) int64 { a.paste(big); return a.n - 1 }, nil, nil},
		{"timeout", []string{"unknown:" + crp.ETimeout}, func(g *termRig, a *tgen) int64 {
			testenv.HookTmux(g.t, g.rec, "load-buffer", "sleep 3")
			return a.keys("x")
		}, func(g *termRig) { testenv.HookTmux(g.t, g.rec, "load-buffer", "") }, regexp.MustCompile("^(x\r?)?$")},
		{"write fails", []string{"unknown:" + crp.EInPartial}, func(g *termRig, a *tgen) int64 {
			testenv.HookTmux(g.t, g.rec, "load-buffer", "exit 1")
			return a.keys("x")
		}, func(g *termRig) { testenv.HookTmux(g.t, g.rec, "load-buffer", "") }, regexp.MustCompile("^(x\r?)?$")},
	} {
		t.Run(h.name, func(t *testing.T) {
			g := newTermRig(t)
			p := g.pane("claude-server-a", "")
			a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
			n := h.make(g, a)
			enter := a.keys("\r") // on the way when the hole comes; one batch with the first, or behind it
			a.want(n, h.want...)
			a.want(enter, append(h.want, "refused:"+crp.ETermHalt)...)
			if h.undo != nil {
				h.undo(g)
			}
			a.want(a.keys("\r"), "refused:"+crp.ETermHalt)
			a.redraw()
			time.Sleep(50 * time.Millisecond)
			a.want(a.keys("\r"), "refused:"+crp.ETermHalt) // an ACKed image without renew
			if raw := p.raw(); raw != "" && (h.pane == nil || !h.pane.MatchString(raw)) {
				t.Fatalf("the pane got %q", raw)
			}
			if out := g.tmux(t, "list-buffers"); out != "" {
				t.Fatalf("buffers left: %s", out)
			}
			was := p.raw()
			a.renew()
			a.want(a.keys("ok"), "applied")
			p.got(was + "ok")
		})
	}
}

// AC-4b for a paste whose next piece does not come within 2 s, then for a new gen instead of renew.
func TestTermPasteWithoutItsEnd(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	t0 := time.Now()
	n := a.tin("p", "začátek", true, 5*time.Second)
	a.want(n, "refused:"+crp.EInExpired)
	if d := time.Since(t0); d < 1800*time.Millisecond || d > 4*time.Second {
		t.Fatalf("refused after %v, want about 2 s", d)
	}
	a.want(a.keys("\r"), "refused:"+crp.ETermHalt)
	p.empty()
	b := c.open("claude-server-a", 80, 24)
	b.want(b.keys("x"), "applied")
	p.got("x")
}

// AC-4c: in copy-mode the first key only ends it, whatever it is.
func TestTermCopyMode(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	want := ""
	for i, s := range []string{"\r", "1", "\x1b", "\x03", "q", "PASTE"} {
		g.tmux(t, "copy-mode", "-t", "=claude-server-a:")
		var n int64
		if s == "PASTE" {
			n = a.paste("vloženo\r")
		} else {
			n = a.keys(s)
		}
		a.want(n, "refused:"+crp.ETermScroll)
		if m := g.tmux(t, "display-message", "-p", "-t", "=claude-server-a:", "#{pane_in_mode}"); m != "0" {
			t.Fatalf("%q: still in the mode", s)
		}
		p.got(want)
		a.renew()
		ok := fmt.Sprintf("ok%d", i)
		a.want(a.keys(ok), "applied")
		want += ok
		p.got(want)
	}
}

// AC-4: the program in the pane prints the marks of an image itself, plain and wrapped. Every image is whole all the same.
func TestTermForgedMarks(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	var rows strings.Builder
	for i := 1; i < 39; i++ {
		fmt.Fprintf(&rows, "\x1b[%d;1HRADEK-%02d-%s", i, i, strings.Repeat("x", 60))
	}
	p.print(rows.String())
	a := g.dial("android-1", link1).open("claude-server-a", 120, 40)
	p.print("\x1b[2J" + rows.String())
	stop := make(chan struct{})
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			select {
			case <-stop:
				return
			case <-time.After(2 * time.Millisecond):
				p.print("\x1b7\x1b[39;1H\x1b[?2026l\x1b[?2026h.\x1b[?2026l\x1bPtmux;\x1b\x1b[?2026l\x1b\\\x1bPtmux;\x1b\x1b[1;1H\x1b\x1b[1;40r\x1b\\\x1b[1;1H\x1b[1;40r\x1b8")
			}
		}
	}()
	time.Sleep(200 * time.Millisecond)
	for range scaled(10, 100) {
		im := a.redraw()
		out := a.output()[im.start:im.end]
		for i := 1; i < 39; i++ {
			if !strings.Contains(out, fmt.Sprintf("RADEK-%02d-", i)) {
				t.Errorf("painted without row %d: %d B", i, len(out))
				break
			}
		}
		time.Sleep(260 * time.Millisecond)
	}
	close(stop)
	<-done
}

// AC-4, 11 §1: tmux wraps usual output of a pane in the same marks. An image drawn in a full output is still a whole one.
func TestTermImageInAFlood(t *testing.T) {
	for _, mode := range []string{"tick", "wide"} {
		t.Run(mode, func(t *testing.T) {
			g := newTermRig(t)
			g.pane("claude-server-a", mode)
			a := g.dial("android-1", link1).open("claude-server-a", 120, 40)
			stop, done := make(chan struct{}), make(chan struct{})
			go func() { // drawings of the status line alone
				defer close(done)
				for i := 0; ; i++ {
					select {
					case <-stop:
						return
					case <-time.After(20 * time.Millisecond):
						_, _ = testenv.Tmux(t, g.sock, "rename-window", "-t", "=claude-server-a:", fmt.Sprint("n", i%7))
					}
				}
			}()
			defer func() { close(stop); <-done }()
			for range scaled(8, 100) {
				im := a.redraw()
				if n := strings.Count(a.output()[im.start:im.end], "RADEK-"); n != 22 {
					t.Fatalf("painted after %d rows of 22", n)
				}
				time.Sleep(260 * time.Millisecond)
			}
		})
	}
}

// AC-4, N4: a pane that may write to the client past tmux gets no terminal, neither before nor during the attach.
func TestTermPassthrough(t *testing.T) {
	for _, v := range []string{"on", "all"} {
		t.Run(v, func(t *testing.T) {
			g := newTermRig(t)
			p := g.pane("claude-server-a", "")
			c := g.dial("android-1", link1)
			a := c.open("claude-server-a", 80, 24)
			testenv.TmuxConf(t, g.sock, "set -g allow-passthrough "+v)
			n := a.keys("x")
			if got := a.result(n); got == "applied" {
				t.Fatal("written with allow-passthrough " + v)
			}
			a.wantEnd("refused:" + crp.ETermTmux)
			c.sub("claude-server-a", 80, 24).wantEnd("refused:" + crp.ETermTmux)
			p.empty()
			testenv.TmuxConf(t, g.sock, "set -g allow-passthrough off")
			c.open("claude-server-a", 80, 24)
		})
	}
}

// AC-4: a tmux client that marks no image never opens the input; the gen ends with E_TERM_IMAGE after 2 s.
func TestTermWithoutTheEndOfAnImage(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	testenv.HookTmux(t, g.rec, "attach-session", `n=$#; for x in "$@"; do [ "$x" = -T ] || [ "$x" = sync ] || set -- "$@" "$x"; done; shift $n`)
	c := g.dial("android-1", link1)
	a := c.sub("claude-server-a", 80, 24)
	t0 := time.Now()
	n := a.keys("x")
	a.wantEnd("refused:" + crp.ETermImage)
	if d := time.Since(t0); d < 1500*time.Millisecond || d > 5*time.Second {
		t.Fatalf("gave up after %v", d)
	}
	a.want(n, "refused:"+crp.ETermLocked)
	a.see(func() {
		if slices.ContainsFunc(a.imgs, func(i image) bool { return i.end >= 0 }) {
			t.Error("painted without a mark")
		}
	})
	p.empty()
}

// AC-8: two devices whose emulators answer every query, 20 attaches: the pane reads nothing. An answer nobody asked
// for, or a second one, is refused.
func TestTermReplies(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c1, c2 := g.dial("android-1", link1), g.dial("desktop-1", link2)
	queries := map[string]string{"\x1b[c": "\x1b[?64;1;2c", "\x1b[>c": "\x1b[>0;276;0c", "\x1b[>q": "\x1bP>|iTerm2 3.0\x1b\\",
		"\x1b]10;?": "\x1b]10;rgb:ff/ff/ff\x1b\\", "\x1b]11;?": "\x1b]11;rgb:1e1e/1e1e/1e1e\x1b\\", "\x1b[6n": "\x1b[4;5R"}
	asked := 0
	for range 10 {
		for _, c := range []*termConn{c1, c2} {
			a := c.open("claude-server-a", 80, 24)
			out := a.output()
			// first what is no single whole answer, while the queries are open
			for _, r := range []string{"\x1b]52;c;eA==\x07", "\x1b[?6cx", "\x1b[?6c\x1b[?6c", "\x02d", "\x1b[I"} {
				a.want(a.tin("r", r, false, 5*time.Second), "refused:"+crp.EInUnsupport)
			}
			for q, r := range queries {
				for _, bad := range []string{r + "x", r + "\x02d", "x" + r, r + r} {
					a.want(a.tin("r", bad, false, 5*time.Second), "refused:"+crp.EInUnsupport)
				}
				if strings.Contains(out, q) {
					asked++
					a.want(a.tin("r", r, false, 5*time.Second), "applied")
					a.want(a.tin("r", r, false, 5*time.Second), "refused:"+crp.EInUnsupport)
				} else {
					a.want(a.tin("r", r, false, 5*time.Second), "refused:"+crp.EInUnsupport)
				}
			}
			a.want(a.keys("\x7f"), "applied") // a refused r does not stop the input
		}
	}
	if asked == 0 {
		t.Fatal("tmux asked nothing: the test shows nothing")
	}
	p.got(strings.Repeat("\x7f", 20))
}

// AC-7: a paste is one bracketed paste without markers inside, whatever another device types meanwhile.
func TestTermPasteIsOnePiece(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	p.print("\x1b[?2004h")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	b := g.dial("desktop-1", link2).open("claude-server-a", 80, 24)
	waitFor(t, 5*time.Second, "bracketed paste", func() bool {
		a.redraw()
		return strings.Contains(a.output(), "\x1b[?2004h")
	})
	text := strings.Repeat("řádek vložení\n", 200<<10/16)
	stop, done := make(chan struct{}), make(chan int)
	go func() {
		n := 0
		for {
			select {
			case <-stop:
				done <- n
				return
			default:
				b.result(b.keys("K"))
				n++
			}
		}
	}()
	a.want(a.paste(text), "applied")
	close(stop)
	typed := <-done
	open, end := "\x1b[200~", "\x1b[201~"
	waitFor(t, 5*time.Second, "the end of the paste", func() bool { return strings.Contains(p.raw(), end) })
	raw := p.raw()
	if strings.Count(raw, open+text+end) != 1 || strings.Count(raw, "K") != typed || len(raw) != len(open+text+end)+typed {
		t.Fatalf("the paste is not whole: %d B, %d keys between", len(raw), typed)
	}
	was := len(raw)
	for _, s := range []string{"a\x1b[201~\rb", "a\x1b[20\x1b[201~1~\rb", "\x1b[2\x1b[20\x1b[200~1~01~x\ry"} {
		a.want(a.paste(s), "applied")
		clean := s
		for strings.Contains(clean, open) || strings.Contains(clean, end) {
			clean = strings.ReplaceAll(strings.ReplaceAll(clean, open, ""), end, "")
		}
		waitFor(t, 5*time.Second, "the paste", func() bool { return strings.HasSuffix(p.raw(), end) && len(p.raw()) > was })
		if got := p.raw()[was:]; got != open+clean+end {
			t.Fatalf("%q arrived as %q", s, got)
		}
		was = len(p.raw())
	}
}

// AC-7: 1 MiB of nested marks is cleaned at once and does not hold the session up.
func TestTermWorstPaste(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	b := g.dial("desktop-1", link2).open("claude-server-a", 80, 24)
	depth := (1 << 20) / 6
	var s bytes.Buffer
	for range depth / 2 {
		s.WriteString("\x1b[2")
	}
	for range depth / 2 {
		s.WriteString("01~")
	}
	stop, worst := make(chan struct{}), make(chan time.Duration)
	go func() {
		var w time.Duration
		for {
			select {
			case <-stop:
				worst <- w
				return
			default:
				t0 := time.Now()
				b.result(b.keys("K"))
				w = max(w, time.Since(t0))
			}
		}
	}()
	t0 := time.Now()
	n := a.paste(s.String() + "x")
	a.want(n, "applied")
	took := time.Since(t0)
	close(stop)
	if w := <-worst; took > 4*time.Second || w > 2*time.Second {
		t.Fatalf("the paste took %v, a key of the other device waited %v", took, w)
	}
}

// AC-7: sizes out of the bounds end the connection before a PTY is made.
func TestTermBadSizes(t *testing.T) {
	g := newTermRig(t)
	testenv.NewTmuxSession(t, g.sock, "claude-server-a")
	for i, d := range [][2]int{{0, 40}, {65535, 40}, {80, 0}, {80, 65535}, {19, 40}, {501, 40}, {80, 4}, {80, 301}} {
		c := g.dialAtt("android-1", link1, int64(i+2))
		c.sub("claude-server-a", d[0], d[1])
		c.wantBye(crp.EProto)
	}
	if n := g.count("attach-session"); n != 0 {
		t.Fatalf("%d attaches", n)
	}
}

// 4.3 Escape: the key behind an Escape comes at least 300 ms later, so nobody reads it as Alt; Alt itself is one read.
func TestTermEscape(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	b := g.dial("desktop-1", link2).open("claude-server-a", 80, 24)
	a.want(a.keys("\x1b\x1b[A"), "applied")
	n := a.keys("\x1b")
	time.Sleep(20 * time.Millisecond)
	m := b.keys("x")
	a.want(n, "applied")
	b.want(m, "applied")
	a.want(a.keys("\x1bb"), "applied")
	p.got("\x1b\x1b[A\x1bx\x1bb")
	var esc time.Time
	for _, r := range p.reads() {
		if s := string(r.b); s == "\x1b" {
			esc = r.at
		} else if d := r.at.Sub(esc); d < 280*time.Millisecond && s != "\x1bb" {
			t.Fatalf("%q %v behind an Escape", s, d)
		} else if strings.HasPrefix(s, "\x1b") && s != "\x1b[A" && s != "\x1bb" {
			t.Fatalf("read %q", s)
		}
	}
}
