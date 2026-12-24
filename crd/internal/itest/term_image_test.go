package itest

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// colours is a screen with another colour of text and ground in every cell, the worst usual image (11 §4).
func colours(cols, rows, shift int) string {
	var b strings.Builder
	for y := 1; y <= rows; y++ {
		fmt.Fprintf(&b, "\x1b[%d;1H", y)
		for x := range cols {
			fmt.Fprintf(&b, "\x1b[38;5;%d;48;5;%dm%c", 16+(x*7+y*13+shift)%216, 16+(x*11+y*5+shift)%216, 'a'+(x+y+shift)%26)
		}
	}
	return b.String() + "\x1b[m"
}

const mbit = 125000 // B/s of 1 Mbit/s

// O-1: a coloured screen comes over 1 Mbit/s, and one that stands still comes to rest.
func TestTermColouredScreen(t *testing.T) {
	for _, d := range [][2]int{{120, 40}, {220, 80}} {
		t.Run(fmt.Sprintf("%dx%d", d[0], d[1]), func(t *testing.T) {
			g := newTermRig(t)
			p := g.pane("claude-server-a", "")
			c := g.dial("android-1", link1)
			c.open("claude-server-a", d[0], d[1]) // the pane has its size, then its picture
			p.print(colours(d[0], d[1]-1, 0) + "\x1b[1;1HKONEC")
			waitFor(t, 10*time.Second, "the picture", func() bool {
				return strings.HasPrefix(g.tmux(t, "capture-pane", "-p", "-t", "=claude-server-a:"), "KONEC")
			})
			a := c.sub("claude-server-a", d[0], d[1], slow(mbit))
			a.painted(1, 12*time.Second)
			// at rest: 3 s without output. tmux draws again after 5 s without an answer to its queries.
			a.wait(30*time.Second, "the screen at rest", func() bool {
				return time.Since(a.imgs[0].at) > 6*time.Second && time.Since(a.lastOut) > 3*time.Second && a.imgs[len(a.imgs)-1].end >= 0
			})
			a.want(a.keys("x"), "applied")
			if d[0] > 120 {
				return
			}
			stop, done := make(chan struct{}), make(chan struct{})
			go func() {
				defer close(done)
				for i := 1; ; i++ {
					select {
					case <-stop:
						return
					case <-time.After(100 * time.Millisecond):
						p.print(colours(d[0], d[1]-1, i))
					}
				}
			}()
			n := a.images()
			a.wait(20*time.Second, "4 images of a changing screen", func() bool { return len(a.imgs) >= n+4 && a.imgs[n+3].end >= 0 })
			close(stop)
			<-done
			a.see(func() {
				for i := n + 1; i < n+4; i++ {
					if gap := a.imgs[i].at.Sub(a.imgs[i-1].at); gap > 5*time.Second {
						t.Errorf("%v between two images", gap)
					}
				}
			})
		})
	}
}

// O-2: a phone that falls behind does not take the window of the desktop; its first key does.
func TestTermWindowOwner(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 60, 40, manual)
	if w := g.window("claude-server-a"); w != "60x39" {
		t.Fatalf("a SUB takes the window: %s", w)
	}
	desk, _ := g.stageA("claude-server-a", 160, 50)
	if out, err := testenv.Tmux(t, g.outer, "send-keys", "-t", desk, "d"); err != nil {
		t.Fatal(out)
	}
	p.got("d")
	if w := g.window("claude-server-a"); w != "160x49" {
		t.Fatalf("the desktop has the window: %s", w)
	}
	a.ack()
	n := a.images()
	for i := range 30 { // over the queue, nobody ACKs
		p.print(colours(160, 49, i))
	}
	time.Sleep(500 * time.Millisecond)
	a.wait(10*time.Second, "the image behind the overflow", func() bool {
		a.ackLocked(int64(len(a.out)))
		return len(a.imgs) > n && a.imgs[len(a.imgs)-1].end >= 0
	})
	a.see(func() { a.manual = false; a.ackLocked(int64(len(a.out))) })
	a.redraw()
	time.Sleep(300 * time.Millisecond)
	if w := g.window("claude-server-a"); w != "160x49" {
		t.Fatalf("an overflow of the phone took the window: %s", w)
	}
	a.want(a.keys("x"), "applied")
	p.got("dx")
	waitFor(t, 3*time.Second, "the window of the phone", func() bool { return g.window("claude-server-a") == "60x39" })
}

// O-3: after a redraw an emulator that was wiped shows what tmux has, and its modes are set.
func TestTermImageIsTheScreen(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 100, 30)
	var text strings.Builder
	for i := 1; i < 30; i++ {
		fmt.Fprintf(&text, "\x1b[%d;1H\x1b[3%dmřádek %d příliš 漢字 👍 žluťoučký", i, i%8, i)
	}
	p.print("\x1b[?2004h\x1b[?1h\x1b=\x1b[?1000h\x1b[?1006h" + text.String())
	waitFor(t, 5*time.Second, "the text", func() bool {
		return strings.Contains(g.tmux(t, "capture-pane", "-p", "-t", "=claude-server-a:"), "řádek 29")
	})
	time.Sleep(200 * time.Millisecond)
	im := a.redraw()
	out := a.output()[im.start:im.end]
	if !strings.HasPrefix(out, "\x1b[?1049h\x1b[?1h\x1b=\x1b[?2004h") {
		t.Fatalf("no modes before the image: %.60q", out)
	}
	want, err := testenv.Tmux(t, g.sock, "capture-pane", "-p", "-t", "=claude-server-a:")
	must(t, err)
	got := strings.Split(g.rendered(out, 100, 30), "\n")
	for i, l := range strings.Split(want, "\n") {
		if i < 29 && got[i] != l {
			t.Fatalf("row %d of the image is %q, on the screen %q", i+1, got[i], l)
		}
	}
	if !strings.Contains(out, "\x1b[?1006h") {
		t.Fatal("the mouse of the pane is not in the image")
	}
}

// O-5: Ctrl-C stops a full output over 1 Mbit/s within 3 s, also while the image is dropped and drawn again.
func TestTermCtrlCStopsTheFlood(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "flood")
	a := g.dial("android-1", link1).open("claude-server-a", 120, 40, slow(mbit))
	n := a.images()
	a.wait(10*time.Second, "an output dropped", func() bool { return len(a.imgs) > n })
	t0 := time.Now()
	for time.Since(t0) < 3*time.Second && !strings.Contains(p.raw(), "\x03") {
		a.result(a.keys("\x03"))
	}
	if !strings.Contains(p.raw(), "\x03") {
		t.Fatal("no Ctrl-C came to the pane within 3 s")
	}
	waitFor(t, 3*time.Second, "the end of the output", func() bool { _, err := os.Stat(filepath.Join(p.dir, "stopped")); return err == nil })
}

// O-6: another size needs no new image and closes nothing; the last one counts, in every state. The same size gives a new
// image, and a request within 250 ms of the last is served later, not dropped.
func TestTermSizes(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.sub("claude-server-a", 80, 24)
	for i := range 5 {
		a.size(81+i, 25+i, false) // while the attach begins
	}
	// an image begun for a size before the last one is not painted; the one behind it is
	a.wait(5*time.Second, "an image of the last size", func() bool { return len(a.imgs) > 0 && a.imgs[len(a.imgs)-1].end >= 0 })
	waitFor(t, 4*time.Second, "the last size", func() bool { return g.window("claude-server-a") == "85x28" })
	time.Sleep(600 * time.Millisecond)
	n := a.images()
	for _, d := range [][2]int{{100, 30}, {60, 40}, {61, 41}} {
		a.size(d[0], d[1], false)
		a.want(a.keys("x"), "applied") // no lock
	}
	waitFor(t, 4*time.Second, "the last size", func() bool { return g.window("claude-server-a") == "61x40" })
	if now := a.images(); now != n {
		t.Fatalf("%d images for another size", now-n)
	}
	a.see(func() { a.cols, a.rows = 61, 41 })
	first := a.redraw()
	second := a.redraw() // at once
	if d := second.at.Sub(first.at); d < 200*time.Millisecond {
		t.Fatalf("two redraws within %v", d)
	}
	// turned over and over while images are made
	for i := range 20 {
		a.size(61, 41, false)
		a.size(40+i, 41, false)
		time.Sleep(time.Duration(i%4*10) * time.Millisecond)
	}
	waitFor(t, 6*time.Second, "the last size", func() bool { return g.window("claude-server-a") == "59x40" })
	a.see(func() { a.cols = 59 })
	a.redraw()
	a.want(a.keys("x"), "applied")
}

// O-7: a slow first attach is waited for. A SIGWINCH without an answer gives one new client of tmux under the same gen.
func TestTermSpareAttach(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	testenv.HookTmux(t, g.rec, "attach-session", "sleep 0.45")
	c := g.dial("android-1", link1)
	c.open("claude-server-a", 80, 24)
	if n := g.count("attach-session"); n != 1 {
		t.Fatalf("%d attaches for a slow one", n)
	}
	// the first client is a child of a shell that keeps the SIGWINCH to itself
	testenv.HookTmux(t, g.rec, "attach-session", `[ -e "$d/spare" ] || { : > "$d/spare"; trap "" WINCH; PATH=${PATH#"$d":} tmux "$@"; exit; }`)
	a := c.open("claude-server-a", 80, 24)
	was := g.count("attach-session")
	tty := strings.TrimSpace(fileText(filepath.Join(g.r.Home, ".claude-remote", "clients"), "itest-"+link1))
	// a tmux client asks for a second drawing once it runs; one that comes late would answer instead of the spare client
	a.wait(5*time.Second, "the second drawing of the attach", func() bool { return strings.Count(string(a.out), "\x1b[1;1H\x1b[1;24r") >= 2 })
	im := a.redraw()
	if !im.redraw || g.count("attach-session") != was+1 {
		t.Fatalf("%d spare attaches", g.count("attach-session")-was)
	}
	time.Sleep(1200 * time.Millisecond) // the end of the own client is no `detached`
	a.see(func() {
		if a.state != "attached" {
			t.Fatalf("TSTATE %s", a.state)
		}
	})
	now := strings.TrimSpace(fileText(filepath.Join(g.r.Home, ".claude-remote", "clients"), "itest-"+link1))
	if now != g.own().tty || tty == "" {
		t.Fatalf("marker %q, was %q, the client is %q", now, tty, g.own().tty)
	}
	a.want(a.keys("x"), "applied")
	p.got("x")
}

// O-8: a quiet terminal takes neither the window nor the marker nor the client of Stage A; its first key takes the window
// and writes the marker.
func TestTermQuiet(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	desk, tty := g.stageA("claude-server-a", 160, 50)
	if out, err := testenv.Tmux(t, g.outer, "send-keys", "-t", desk, "d"); err != nil {
		t.Fatal(out)
	}
	p.got("d")
	dir := filepath.Join(g.r.Home, ".claude-remote", "clients")
	must(t, os.MkdirAll(dir, 0o700))
	must(t, os.WriteFile(filepath.Join(dir, "itest-"+link1), []byte(tty+"\n"), 0o600))
	a := g.dial("android-1", link1).open("claude-server-a", 60, 40, quiet)
	a.redraw()
	untouched := func(when string) {
		t.Helper()
		if w := g.window("claude-server-a"); w != "160x49" {
			t.Fatalf("%s: window %s", when, w)
		}
		if m := fileText(dir, "itest-"+link1); m != tty+"\n" || len(g.clients()) != 2 {
			t.Fatalf("%s: marker %q, clients %v", when, m, g.clients())
		}
	}
	untouched("quiet")
	a.want(a.keys("x"), "applied")
	waitFor(t, 3*time.Second, "the window", func() bool { return g.window("claude-server-a") == "60x39" })
	waitFor(t, 3*time.Second, "the marker", func() bool { return strings.TrimSpace(fileText(dir, "itest-"+link1)) == g.own().tty })
	if len(g.clients()) != 2 {
		t.Fatal("the first key of a quiet terminal detached somebody")
	}
}
