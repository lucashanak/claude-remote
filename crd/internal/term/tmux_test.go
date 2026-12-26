package term

import (
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// real is a handler on a private tmux server whose sessions write what they get into a file.
type real struct {
	t    *testing.T
	root *testenv.Root
	sock string
	g    *tmuxgate.Gate
	h    *Handler
	tab  *daemon.TermTable
	mu   sync.Mutex
	got  []crp.Frame
	out  int64 // sent
	o    int64 // ACKed
	n    int64
	hold bool // no ACKs
}

func newReal(t *testing.T) *real {
	testenv.RequireTmux(t)
	r := &real{t: t, root: testenv.NewRoot(t)}
	r.sock = r.root.GuardedSocket()
	testenv.StartTmux(t, r.sock, "s", "t")
	for _, s := range []string{"s", "t"} {
		r.tmux("respawn-pane", "-k", "-t", s+":", "bash -c 'stty raw -echo; exec cat > "+r.file(s)+"'")
	}
	paths := daemon.Paths{CR: filepath.Join(r.root.Home, ".claude-remote"), Test: true, Root: r.root.Dir, TmuxSock: r.sock}
	r.g = &tmuxgate.Gate{Sock: r.sock, Allowed: paths.UnderRoot}
	r.h = New(gate{r.g}, paths, func(ev string, kv ...any) { t.Log(ev, kv) })
	stop := make(chan struct{})
	go r.h.watch(stop)
	r.tab = daemon.NewTermTable("A", r.h, func(f crp.Frame) {
		r.mu.Lock()
		defer r.mu.Unlock()
		r.got = append(r.got, f)
		if f.Type == crp.TOUT {
			r.out, _ = crp.Int(f.Header, "o")
		}
	}, time.Now)
	t.Cleanup(func() {
		r.tab.Close()
		close(stop)
		r.until("all closed", func() bool { r.h.mu.Lock(); defer r.h.mu.Unlock(); return r.h.open == 0 })
	})
	r.until("panes run", func() bool { _, a := os.Stat(r.file("s")); _, b := os.Stat(r.file("t")); return a == nil && b == nil })
	return r
}

func (r *real) file(s string) string { return filepath.Join(r.root.Dir, "in-"+s) }

func (r *real) tmux(args ...string) string {
	r.t.Helper()
	out, err := testenv.Tmux(r.t, r.sock, args...)
	if err != nil {
		r.t.Fatal(args, out)
	}
	return strings.TrimSpace(out)
}

func (r *real) until(what string, f func() bool) {
	r.t.Helper()
	for end := time.Now().Add(10 * time.Second); !f(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(end) {
			r.t.Fatal("timed out: " + what)
		}
	}
}

// saw: a frame of typ with this text, or blob, came; ACKs on the way.
func (r *real) saw(typ crp.Type, text string) bool {
	r.mu.Lock()
	all, o, found := "", r.out, false
	for _, f := range r.got {
		if f.Type == typ {
			all += fmt.Sprint(f.Header) + string(f.Blob)
		}
	}
	found = strings.Contains(all, text)
	hold := r.hold
	r.mu.Unlock()
	if o > r.o && !hold {
		r.o = o
		if err := r.tab.Ack(crp.Obj{"s": map[string]any{"gen": int64(1), "o": o}}); err != nil {
			r.t.Fatal(err)
		}
	}
	return found
}

func (r *real) clear() { r.mu.Lock(); r.got = nil; r.mu.Unlock() }

func (r *real) open(cols, rows int64) {
	r.t.Helper()
	if err := r.tab.Frame(crp.NewFrame(crp.SUB, crp.Obj{"sid": "s", "gen": int64(1), "cols": cols, "rows": rows, "marker": "m"}, nil)); err != nil {
		r.t.Fatal(err)
	}
	r.until("the first image", func() bool { return r.saw(crp.TOUT, "painted:true") })
}

func (r *real) in(k, blob string) {
	r.t.Helper()
	r.saw(crp.TOUT, "")
	r.n++
	if err := r.tab.Frame(crp.NewFrame(crp.TIN, crp.Obj{"sid": "s", "gen": int64(1), "n": r.n, "k": k,
		"exp": time.Now().Add(5 * time.Second).UnixMilli()}, []byte(blob))); err != nil {
		r.t.Fatal(err)
	}
	r.until("the answer", func() bool {
		r.mu.Lock()
		defer r.mu.Unlock()
		for _, f := range r.got {
			if n, _ := crp.Int(f.Header, "n"); f.Type == crp.TINACK && n >= r.n {
				if f.Header["st"] != crp.InApplied {
					r.t.Fatalf("%q: %v", blob, f.Header)
				}
				return true
			}
		}
		return false
	})
}

func (r *real) size(cols, rows int64) {
	if err := r.tab.Frame(crp.NewFrame(crp.TSIZE, crp.Obj{"sid": "s", "gen": int64(1), "cols": cols, "rows": rows}, nil)); err != nil {
		r.t.Fatal(err)
	}
}

// All keys of the table through the guarded write arrive as tmux types them itself, none as its name.
func TestRealKeys(t *testing.T) {
	r := newReal(t)
	for _, l := range strings.Split(strings.TrimSpace(keysTSV), "\n") {
		x, name, _ := strings.Cut(l, "\t")
		b, _ := hex.DecodeString(x)
		w := tmuxgate.TermWrite{Pane: "%0", Text: []byte("|"), Buf: r.h.bufs.New()}
		switch name {
		case "cut":
			continue
		case "text":
			w.Text = append(w.Text, b...)
			w.Text = append(w.Text, '#')
			r.tmux("send-keys", "-t", "%1", "-l", "|"+string(b)+"#")
		default:
			w.Keys = []string{name}
			r.tmux("send-keys", "-t", "%1", "|", name)
		}
		if ok, err := r.g.TermWrite(w); !ok || err != nil {
			t.Fatal(name, ok, err)
		}
	}
	read := func(s string) string { b, _ := os.ReadFile(r.file(s)); return string(b) }
	r.until("the last key", func() bool { return len(read("s")) == len(read("t")) && len(read("s")) > 154 })
	if read("s") != read("t") {
		t.Fatalf("%q\n%q", read("s"), read("t"))
	}
}

func TestRealTerminal(t *testing.T) {
	r := newReal(t)
	if s, _, _ := r.g.TermSession("s"); s.Mouse != mouse35a {
		t.Errorf("the mouse bindings of this tmux are not those of 3.5a:\n%s", s.Mouse)
	}
	ptys := func() string { return r.tmux("list-clients", "-F", "#{client_tty} #{client_flags}") }
	r.open(100, 30)
	if s := r.tmux("display-message", "-p", "-t", "=s:", "#{window_width}x#{window_height}"); s != "100x29" {
		t.Error("window", s)
	}
	tty, _, _ := strings.Cut(ptys(), " ")
	if b, _ := os.ReadFile(filepath.Join(r.h.paths.CR, "clients", "m")); string(b) != tty {
		t.Errorf("marker %q", b)
	}
	// the prefix, a paste and Alt go into the pane; tmux takes none of them
	r.in("k", "ž\x02d\x1bx\r")
	r.in("p", "a\nb")
	want := "ž\x02d\x1bx\ra\nb"
	r.until("keys", func() bool { b, _ := os.ReadFile(r.file("s")); return len(b) >= len(want) })
	if b, _ := os.ReadFile(r.file("s")); string(b) != want {
		t.Errorf("typed %q", b)
	}
	r.size(120, 40)
	r.until("the size", func() bool {
		return r.tmux("display-message", "-p", "-t", "=s:", "#{window_width}x#{window_height}") == "120x39"
	})
	time.Sleep(redrawGap)
	r.saw(crp.TOUT, "")
	r.clear()
	r.size(120, 40)
	r.until("a new image", func() bool { return r.saw(crp.TOUT, "redraw:true") && r.saw(crp.TOUT, "painted:true") })
	// a wheel over the pane opens copy-mode by tmux's own binding once the mouse is on
	r.tmux("set", "-t", "=s:", "mouse", "on")
	r.in("m", "\x1b[<64;5;5M")
	if s := r.tmux("display-message", "-p", "-t", "=s:", "#{pane_mode}"); s != "copy-mode" {
		t.Errorf("the wheel did nothing, mode %q", s)
	}
	// another client takes the window: a forced image does not take it back
	other, err := r.g2()
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		b := make([]byte, 4096)
		for {
			if _, err := other.Read(b); err != nil {
				return
			}
		}
	}()
	r.until("the other size", func() bool { return r.tmux("display-message", "-p", "-t", "=s:", "#{window_width}") == "90" })
	r.clear()
	r.size(120, 40)
	r.until("a new image", func() bool { return r.saw(crp.TOUT, "redraw:true") && r.saw(crp.TOUT, "painted:true") })
	if s := r.tmux("display-message", "-p", "-t", "=s:", "#{window_width}"); s != "90" {
		t.Error("the redraw took the window:", s)
	}
	other.Close()
	other.Wait()
	r.tmux("split-window", "-t", "=s:", "sleep 3600")
	r.clear()
	r.until("an image of the new pane", func() bool { return r.saw(crp.TOUT, "redraw:true") })
	r.tmux("detach-client", "-t", tty)
	r.until("the end", func() bool { return r.saw(crp.TSTATE, "reason:external") })
	if s := ptys(); s != "" {
		t.Error("clients left", s)
	}
}

func (r *real) g2() (Client, error) {
	return openClient(r.g, r.tmux("display-message", "-p", "-t", "=s:", "#{session_id}"), 90, 20, false)
}

// Fast output that the client does not take is dropped and drawn anew; the last lines are right.
func TestRealOverflow(t *testing.T) {
	r := newReal(t)
	r.open(100, 30)
	r.mu.Lock()
	r.hold = true
	r.mu.Unlock()
	r.tmux("respawn-pane", "-k", "-t", "=s:", "bash -c 'for i in {1..300}; do printf \"%0.s$i-\" {1..700}; done; echo; echo KONEC; exec sleep 3600'")
	r.until("a drop", func() bool { r.h.mu.Lock(); defer r.h.mu.Unlock(); return r.h.counts["drops"] > 0 })
	r.until("the pane is done", func() bool { return strings.Contains(r.tmux("capture-pane", "-p", "-t", "=s:"), "KONEC") })
	r.mu.Lock()
	r.hold = false
	r.mu.Unlock()
	r.until("the new image", func() bool { return r.saw(crp.TOUT, "redraw:true") && r.saw(crp.TOUT, "KONEC") })
}

// The end of a session, and of a server, end the terminal; nothing stays in /dev/pts, however many come and go.
func TestRealEndsLeaveNoPTY(t *testing.T) {
	if daemon.FreePTYs() < 200 {
		t.Fatal("too few PTYs free for this test")
	}
	r := newReal(t)
	r.open(80, 24)
	r.tmux("kill-pane", "-t", "=s:")
	r.until("the end", func() bool { return r.saw(crp.TSTATE, "reason:ended") })
	for i := range int64(12) {
		if err := r.tab.Frame(crp.NewFrame(crp.SUB, crp.Obj{"sid": "t", "gen": i + 2, "cols": int64(80), "rows": int64(24), "marker": "m"}, nil)); err != nil {
			t.Fatal(err)
		}
	}
	r.until("the last one", func() bool { return r.saw(crp.TSTATE, "gen:13") })
	r.until("its client", func() bool { return r.tmux("list-clients") != "" })
	testenv.KillTmux(t, r.sock)
	r.until("the end", func() bool { r.h.mu.Lock(); defer r.h.mu.Unlock(); return r.h.open == 0 })
	fds, _ := os.ReadDir("/proc/self/fd")
	for _, f := range fds {
		if x, _ := os.Readlink("/proc/self/fd/" + f.Name()); strings.Contains(x, "ptmx") || strings.HasPrefix(x, "/dev/pts/") {
			t.Error("a PTY is still open:", x)
		}
	}
	if es := testenv.Orphans(); len(es) != 0 {
		t.Error("processes left", es)
	}
}

// A client is bound to no thread of crd (no Pdeathsig): Go ends threads when it likes.
func TestClientOutlivesItsThread(t *testing.T) {
	r := newReal(t)
	type started struct {
		cl  Client
		err error
	}
	c := make(chan started, 1)
	id := r.tmux("display-message", "-p", "-t", "=s:", "#{session_id}")
	go func() {
		runtime.LockOSThread() // never unlocked: the thread ends with this goroutine
		cl, err := openClient(r.g, id, 80, 24, false)
		c <- started{cl, err}
	}()
	x := <-c
	if x.err != nil {
		t.Fatal(x.err)
	}
	ended := make(chan struct{})
	go func() { x.cl.Wait(); close(ended) }()
	select {
	case <-ended:
		t.Fatal("the client died with the thread that started it")
	case <-time.After(time.Second):
	}
	x.cl.Close()
	<-ended
}

func TestIoctlTakesThreeRequests(t *testing.T) {
	f, err := os.Open("/dev/null")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if err := ioctl(f, 0x5413, nil); err == nil || err.Error() != "invalid argument" {
		t.Fatal(err)
	}
}
