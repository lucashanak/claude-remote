package itest

import (
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// AC-2: the terminal belongs to the session it was opened on, not to its name.
func TestTermKeepsItsSession(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	g.tmux(t, "rename-session", "-t", "=claude-server-a", "claude-server-c")
	other := g.pane("claude-server-a", "")
	a.want(a.keys("x"), "applied")
	p.got("x")
	other.empty()
	// the session goes, its name is there again
	testenv.KillTmuxSession(t, g.sock, "claude-server-c")
	n := a.keys("y")
	if got := a.result(n); got == "applied" {
		t.Fatal("written after the end of the session")
	}
	a.wantEnd("gone:ended")
	other.empty()
}

// AC-2: detach-on-destroy off moves a client to another session: no attach with it, and nothing goes there when it comes
// later.
func TestTermDetachOnDestroy(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	b := g.pane("claude-server-b", "")
	c := g.dial("android-1", link1)
	testenv.TmuxConf(t, g.sock, "set -g detach-on-destroy off")
	c.sub("claude-server-a", 80, 24).wantEnd("refused:" + crp.ETermTmux)
	testenv.TmuxConf(t, g.sock, "set -g detach-on-destroy on")
	a := c.open("claude-server-a", 80, 24)
	testenv.TmuxConf(t, g.sock, "set -g detach-on-destroy off")
	testenv.KillTmuxSession(t, g.sock, "claude-server-a")
	if got := a.result(a.keys("x")); got == "applied" {
		t.Fatal("written")
	}
	a.ended(4 * time.Second)
	b.empty()
}

// AC-2, R7: somebody switches our client to another session: not one byte goes there, its screen is seen for 1 s at most
// (and a margin for a loaded box).
func TestTermSwitchClient(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	b := g.pane("claude-server-b", "")
	b.print("CIZI-OBRAZ")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	t0 := time.Now()
	g.tmux(t, "switch-client", "-c", g.own().tty, "-t", "=claude-server-b")
	if got := a.result(a.keys("x")); got == "applied" {
		t.Fatal("written while the client shows another session")
	}
	a.ended(4 * time.Second)
	if d := a.stateAt.Sub(t0); d > 2*time.Second {
		t.Fatalf("the other session was on the screen for %v", d)
	}
	p.empty()
	b.empty()
	waitFor(t, 3*time.Second, "the client to go", func() bool { return g.ownCount() == 0 })
}

// AC-2: another tmux server with the same names.
func TestTermAnotherServer(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	testenv.KillTmux(t, g.sock)
	waitFor(t, 5*time.Second, "the end of the server", func() bool { return testenv.TmuxPid(t, g.sock) == 0 })
	testenv.StartTmux(t, g.sock, "keep")
	p := g.pane("claude-server-a", "")
	if got := a.result(a.keys("x")); got == "applied" {
		t.Fatal("written into another server")
	}
	if st := a.ended(6 * time.Second); st != "gone:ended" && st != "gone:server-changed" {
		t.Fatal(st)
	}
	p.empty()
}

// AC-2: the active pane changes: the key is refused, a new image comes, and only its ACK opens the new pane. AC-4d:
// Ctrl-C does not pass to a pane nobody saw.
func TestTermActivePane(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24, manual)
	images := a.images()
	g.tmux(t, "split-window", "-t", "=claude-server-a:", "sleep 3600")
	q := g.fill("=claude-server-a:", "")
	a.want(a.keys("\x03"), "refused:"+crp.ETermPane)
	a.want(a.keys("x"), "refused:"+crp.ETermHalt, "refused:"+crp.ETermPane, "refused:"+crp.ETermLocked)
	im := a.painted(images+1, 5*time.Second)
	if !im.redraw {
		t.Fatal("the image of the new pane has no redraw")
	}
	p.empty()
	q.empty()
	a.renew()
	a.want(a.keys("x"), "applied")
	p.empty()
	q.got("x")
}

// AC-2: a server that does not answer is no proof of anything: the attach stays.
func TestTermServerStandsStill(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	wake := g.freeze()
	time.Sleep(5 * time.Second)
	wake()
	time.Sleep(1500 * time.Millisecond)
	a.see(func() {
		if a.state != "attached" {
			t.Fatalf("TSTATE %s", a.state)
		}
	})
	a.want(a.keys("x"), "applied")
	p.got("x")
}

// AC-12: a client detached from outside is reported and not attached again; a newer link of the device takes over aloud.
func TestTermDetachedAndSuperseded(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	g.tmux(t, "detach-client", "-t", g.own().tty)
	a.wantEnd("detached:external")
	n := g.count("attach-session")
	time.Sleep(2 * time.Second)
	if g.ownCount() != 0 || g.count("attach-session") != n {
		t.Fatal("attached again on its own")
	}
	c.open("claude-server-a", 80, 24)
	d := g.dialAtt("android-1", link1, 2)
	c.wantBye(crp.Superseded)
	waitFor(t, 3*time.Second, "the clients of the old link to go", func() bool { return g.ownCount() == 0 })
	b := d.open("claude-server-a", 80, 24)
	b.want(b.keys("x"), "applied")
	p.got("x")
}

// AC-14: the marker names the client of Stage A that the terminal replaces: only a tty attached to the same session.
func TestTermMarker(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	g.pane("claude-server-b", "")
	dir := filepath.Join(g.r.Home, ".claude-remote", "clients")
	must(t, os.MkdirAll(dir, 0o700))
	m := filepath.Join(dir, "itest-"+link1)
	_, same := g.stageA("claude-server-a", 80, 24)
	_, foreign := g.stageA("claude-server-b", 80, 24)
	attached := func(tty string) bool {
		for _, c := range g.clients() {
			if c.tty == tty {
				return true
			}
		}
		return false
	}
	c := g.dial("android-1", link1)
	target := filepath.Join(g.r.Dir, "cil")
	must(t, os.WriteFile(target, []byte(same+"\n"), 0o600))
	for name, put := range map[string]func(){
		"tty of another session": func() { must(t, os.WriteFile(m, []byte(foreign+"\n"), 0o600)) },
		"path before the tty":    func() { must(t, os.WriteFile(m, []byte("x "+same+"\n"), 0o600)) },
		"two lines":              func() { must(t, os.WriteFile(m, []byte(same+"\n"+same+"\n"), 0o600)) },
		"symlink":                func() { testenv.SafeSymlink(t, target, m) },
		"fifo":                   func() { must(t, syscall.Mkfifo(m, 0o600)) },
	} {
		must(t, testenv.SafeRemoveAll(m))
		put()
		c.open("claude-server-a", 80, 24)
		if !attached(same) || !attached(foreign) {
			t.Fatalf("%s: a client was detached", name)
		}
		if st, err := os.Lstat(m); err != nil || !st.Mode().IsRegular() || strings.TrimSpace(fileText(dir, "itest-"+link1)) != g.own().tty {
			t.Fatalf("%s: the marker is %v %q", name, st, fileText(dir, "itest-"+link1))
		}
		if b, _ := os.ReadFile(target); string(b) != same+"\n" {
			t.Fatalf("%s: the target of the link is %q", name, b)
		}
	}
	must(t, os.WriteFile(m, []byte(same+"\n"), 0o600))
	last := c.open("claude-server-a", 80, 24)
	for end := time.Now().Add(3 * time.Second); attached(same); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(end) { // told apart: tmux did not answer crd in time (term-marker), or the marker was not ours any more
			t.Fatalf("the own client %s of Stage A stays; marker %q, crd's %q, detach-client called %d times, state %s\n%s", same,
				fileText(dir, "itest-"+link1), g.own().tty, g.count("detach-client"), last.state, g.d.log())
		}
	}
	if !attached(foreign) {
		t.Fatal("the client of another session went too")
	}
}

// 2.3 bod 2: a second SUB on a sid replaces the first without a TSTATE; one client of tmux at a time.
func TestTermSecondSub(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	b := c.open("claude-server-a", 100, 30)
	g.own()
	a.see(func() {
		if a.state != "attached" {
			t.Fatalf("the old gen got TSTATE %s", a.state)
		}
	})
	b.want(b.keys("x"), "applied")
	p.got("x")
	c.sub("neni", 80, 24).wantEnd("refused:" + crp.ENoSession)
	c.sub("claude-server-", 80, 24).wantEnd("refused:" + crp.ENoSession) // no match by prefix
}
