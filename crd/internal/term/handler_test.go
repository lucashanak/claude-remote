package term

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// tmuxFake is a tmux server with one pane a session; a client draws a whole image at its start and at every SIGWINCH.
type tmuxFake struct {
	moves    bool     // the program of the pane asks for moves of the mouse
	noBox    int      // so many writes with See find something else
	asked    []string // for what: See and Saw
	boxed    []string // what asked for the screen, typed or not
	mu       sync.Mutex
	h        *Handler
	ses      map[string]*tmuxgate.TermSession
	look     tmuxgate.TermClient // laid over every client
	clients  []*clientFake
	calls    []string
	mouse    string
	free     int
	guard    error
	lookErr  error
	writeErr error
	refuse   bool
	reuse    bool   // every client gets the same tty, and ended ones stay listed
	mute     bool   // SIGWINCH is swallowed
	dims     [2]int // the size tmux still knows, 0 = that of the client
	blank    bool   // a client draws nothing
	on       func(call string)
	mode     string
	bufs     []string
	wrote    []string
}

type clientFake struct {
	f          *tmuxFake
	sid, tty   string
	pid        int64
	cols, rows int
	win        [2]int // of the window, 0 = that of the client
	key        *tmuxgate.SessionKey
	ignore     bool
	out        chan []byte
	rest       []byte
	closed     chan struct{}
	once       sync.Once
	gone       bool
	winch      int
	written    string
}

func (f *tmuxFake) call(s string) {
	f.mu.Lock()
	f.calls = append(f.calls, s)
	on := f.on
	f.mu.Unlock()
	if on != nil {
		on(s)
	}
}

func (f *tmuxFake) Guard() (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return "i", f.guard
}
func (f *tmuxFake) Buffers() ([]string, error) { return nil, nil }
func (f *tmuxFake) DeleteBuffer(n string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.bufs = append(f.bufs, n)
	return nil
}

func (f *tmuxFake) TermSession(sid string) (tmuxgate.TermSession, bool, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	s := f.ses[sid]
	if s == nil {
		return tmuxgate.TermSession{}, false, nil
	}
	x := *s
	x.Mouse = f.mouse
	return x, true, nil
}

func (f *tmuxFake) TermAlive(k tmuxgate.SessionKey) (session, server bool, err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, s := range f.ses {
		session = session || s.Key == k
		server = server || s.Key.Pid == k.Pid
	}
	return session, server, f.lookErr
}

func (f *tmuxFake) TermLook() (tmuxgate.TermLook, error) {
	f.call("look")
	f.mu.Lock()
	defer f.mu.Unlock()
	l := tmuxgate.TermLook{Mouse: f.mouse}
	for _, c := range f.clients {
		if c.gone && !f.reuse {
			continue
		}
		s, x := f.ses[c.sid], f.look
		if s == nil {
			continue
		}
		x.TTY, x.Pid, x.Key, x.Created, x.Pane, x.Passthrough, x.Mode = c.tty, c.pid, s.Key, s.Created, s.Pane, s.Passthrough, f.mode
		if c.key != nil {
			x.Key = *c.key
		}
		x.Cols, x.Rows, x.StatusRows, x.WinCols, x.WinRows = c.cols, c.rows, 1, c.cols, c.rows-1
		if f.dims[0] > 0 {
			x.Cols, x.Rows, x.WinCols, x.WinRows = f.dims[0], f.dims[1], f.dims[0], f.dims[1]-1
		}
		if c.win[0] > 0 {
			x.WinCols, x.WinRows = c.win[0], c.win[1]
		}
		x.Panes = [][4]int{{0, 0, x.WinCols - 1, x.WinRows - 1}}
		if f.moves {
			x.Moves = x.Panes
		}
		l.Clients = append(l.Clients, x)
	}
	return l, f.lookErr
}

func (f *tmuxFake) TermWrite(w tmuxgate.TermWrite) (bool, error) {
	f.call("write")
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.writeErr != nil || f.refuse {
		return false, f.writeErr
	}
	s := string(w.Text)
	if w.Paste {
		s = "<" + s + ">"
	}
	if w.See != "" {
		f.asked = append(f.asked, strings.TrimSuffix(w.See+" "+strings.ReplaceAll(w.Saw, "\n", "|")+" "+w.Sum, " "))
		f.boxed = append(f.boxed, strings.TrimSpace(s+" "+strings.Join(w.Keys, " ")))
		if f.noBox > 0 {
			f.noBox--
			return false, tmuxgate.ErrNotSeen
		}
	}
	f.wrote = append(f.wrote, strings.TrimSpace(s+" "+strings.Join(w.Keys, " ")))
	return true, nil
}

func (f *tmuxFake) CancelMode(p string) error {
	f.call("cancel " + p)
	return nil
}

func (f *tmuxFake) find(tty string) *clientFake {
	for _, c := range f.clients {
		if c.tty == tty && !c.gone {
			return c
		}
	}
	return nil
}

func (f *tmuxFake) IgnoreSize(tty string, on bool) error {
	f.call(fmt.Sprintf("ignore %s %v", tty, on))
	f.mu.Lock()
	defer f.mu.Unlock()
	f.find(tty).ignore = on
	return nil
}

func (f *tmuxFake) DetachClient(tty string) error {
	f.call("detach " + tty)
	if c := f.find(tty); c != nil {
		c.Close()
	}
	return nil
}

func (f *tmuxFake) FreePTYs() int { f.mu.Lock(); defer f.mu.Unlock(); return f.free }

func (f *tmuxFake) Open(id string, cols, rows int, ignore bool) (Client, error) {
	f.mu.Lock()
	sid := ""
	for n, s := range f.ses {
		if s.Key.ID == id {
			sid = n
		}
	}
	if sid == "" {
		f.mu.Unlock()
		return nil, errors.New("no session " + id)
	}
	n := len(f.clients) + 1
	c := &clientFake{f: f, sid: sid, tty: fmt.Sprintf("/dev/pts/%d", 9000+n), pid: int64(n), cols: cols, rows: rows, ignore: ignore,
		out: make(chan []byte, 1000), closed: make(chan struct{})}
	if f.reuse {
		c.tty = "/dev/pts/9000"
	}
	f.clients = append(f.clients, c)
	blank := f.blank
	f.mu.Unlock()
	f.call("open " + sid)
	if !blank {
		c.image("img")
	}
	return c, nil
}

func (c *clientFake) image(s string) {
	c.out <- []byte(fmt.Sprintf(gone+"\x1b[1;1H\x1b[1;%dr%s%s%s", c.rows, begin, s, end))
}
func (c *clientFake) TTY() string { return c.tty }
func (c *clientFake) Pid() int64  { return c.pid }
func (c *clientFake) Wait()       {}
func (c *clientFake) Drained(time.Duration) {
	c.f.call("drained")
}
func (c *clientFake) SetSize(cols, rows int) error {
	c.f.mu.Lock()
	c.cols, c.rows = cols, rows
	c.f.mu.Unlock()
	c.f.call(fmt.Sprintf("size %dx%d", cols, rows))
	return nil
}
func (c *clientFake) Winch() error {
	c.f.call("winch " + c.tty)
	c.f.mu.Lock()
	c.winch++
	mute := c.f.mute
	c.f.mu.Unlock()
	if !mute {
		c.image("again")
	}
	return nil
}
func (c *clientFake) Write(b []byte) (int, error) {
	c.f.mu.Lock()
	defer c.f.mu.Unlock()
	c.written += string(b)
	return len(b), nil
}
func (c *clientFake) Close() error {
	c.once.Do(func() { c.f.call("close"); c.f.mu.Lock(); c.gone = true; c.f.mu.Unlock(); close(c.closed) })
	return nil
}
func (c *clientFake) Read(b []byte) (int, error) {
	for len(c.rest) == 0 {
		select {
		case c.rest = <-c.out:
		case <-c.closed:
			return 0, io.EOF
		}
	}
	n := copy(b, c.rest)
	c.rest = c.rest[n:]
	return n, nil
}

// bed is a handler on a fake tmux and one connection to it, in fake time.
type bed struct {
	t     *testing.T
	f     *tmuxFake
	h     *Handler
	mu    sync.Mutex
	log   []string
	stop  chan struct{}
	conns []*conn
}

type conn struct {
	b    *bed
	tab  *daemon.TermTable
	mu   sync.Mutex
	got  []crp.Frame
	o    map[int64]int64
	auto bool // ACK all output
	n    map[int64]int64
}

func inBed(t *testing.T, f func(b *bed)) {
	t.Helper()
	root := testenv.NewRoot(t)
	synctest.Test(t, func(t *testing.T) {
		b := &bed{t: t, stop: make(chan struct{}), f: &tmuxFake{free: 500, mouse: mouse35a, ses: map[string]*tmuxgate.TermSession{}}}
		for i, n := range []string{"s", "t"} {
			b.f.ses[n] = &tmuxgate.TermSession{Key: tmuxgate.SessionKey{Pid: 7, Start: "1", ID: fmt.Sprintf("$%d", i)}, Created: "5",
				Version: "3.5a", Pane: fmt.Sprintf("%%%d", i), Passthrough: "off", DetachOnDestroy: "on"}
		}
		b.h = New(b.f, daemon.Paths{CR: filepath.Join(root.Home, ".claude-remote"), Test: true, Root: root.Dir}, func(ev string, kv ...any) {
			b.mu.Lock()
			b.log = append(b.log, ev+" "+fmt.Sprint(kv...))
			b.mu.Unlock()
		})
		go b.h.watch(b.stop)
		defer b.close()
		f(b)
	})
}

func (b *bed) close() {
	b.t.Helper()
	b.f.set(func() { b.f.on = nil })
	for _, c := range b.conns {
		c.tab.Close()
	}
	close(b.stop)
	time.Sleep(3 * time.Minute)
	b.h.mu.Lock()
	defer b.h.mu.Unlock()
	if len(b.h.all) != 0 || b.h.open != 0 || b.h.writing != 0 || b.h.mem.used.Load() != 0 || len(b.h.last) != 0 {
		b.t.Errorf("left: %d attaches, %d clients, %d writing, %d B, %d last", len(b.h.all), b.h.open, b.h.writing, b.h.mem.used.Load(), len(b.h.last))
	}
	for _, c := range b.f.clients {
		if !c.gone {
			b.t.Error("a client was not closed")
		}
	}
}

func (b *bed) conn(id string) *conn {
	c := &conn{b: b, auto: true, o: map[int64]int64{}, n: map[int64]int64{}}
	c.tab = daemon.NewTermTable(id, b.h, func(f crp.Frame) {
		c.mu.Lock()
		defer c.mu.Unlock()
		c.got = append(c.got, f)
	}, time.Now)
	b.conns = append(b.conns, c)
	return c
}

func (c *conn) frame(typ crp.Type, sid string, gen int64, h crp.Obj, blob string) {
	c.b.t.Helper()
	h["sid"], h["gen"] = sid, gen
	if err := c.tab.Frame(crp.NewFrame(typ, h, []byte(blob))); err != nil {
		c.b.t.Fatal(typ, err)
	}
}

func (c *conn) sub(sid string, gen int64, extra ...string) {
	h := crp.Obj{"cols": int64(80), "rows": int64(24), "marker": "dev-" + sid}
	for _, e := range extra {
		if e == "quiet" {
			h["quiet"] = true
		} else {
			h["marker"] = e
		}
	}
	c.frame(crp.SUB, sid, gen, h, "")
	c.pump()
}

// pump lets everything run and ACKs the output.
func (c *conn) pump() {
	for {
		synctest.Wait()
		if !c.auto || !c.ack() {
			return
		}
	}
}

func (c *conn) ack() bool {
	news := false
	acks := crp.Obj{}
	c.mu.Lock()
	for _, f := range c.got {
		if f.Type == crp.TOUT {
			gen, _ := crp.Int(f.Header, "gen")
			o, _ := crp.Int(f.Header, "o")
			if o > c.o[gen] {
				c.o[gen], news = o, true
				acks[f.Header["sid"].(string)] = map[string]any{"gen": gen, "o": o}
			}
		}
	}
	c.mu.Unlock()
	if err := c.tab.Ack(acks); err != nil {
		c.b.t.Fatal(err)
	}
	return news
}

type see string

func (c *conn) send(k, sid string, gen int64, blob string, extra ...any) {
	c.b.t.Helper()
	c.n[gen]++
	h := crp.Obj{"n": c.n[gen], "k": k, "exp": time.Now().Add(5 * time.Second).UnixMilli()}
	for _, e := range extra {
		switch x := e.(type) {
		case time.Duration:
			h["exp"] = time.Now().Add(x).UnixMilli()
		case string:
			h[x] = true
		case see:
			h["see"] = string(x)
		case rows:
			h["saw"] = string(x)
		case sum:
			h["sum"] = strings.Repeat(string(x), 64)
		}
	}
	c.frame(crp.TIN, sid, gen, h, blob)
}

// in sends one input, waits d and returns all results of the gen since the last call.
func (c *conn) in(k, sid string, gen int64, blob string, d time.Duration, extra ...any) string {
	c.b.t.Helper()
	c.send(k, sid, gen, blob, extra...)
	time.Sleep(d)
	c.pump()
	return c.take(crp.TINACK, gen)
}

// take removes the frames of a type from what came and prints them.
func (c *conn) take(typ crp.Type, gen int64) string {
	synctest.Wait()
	c.mu.Lock()
	defer c.mu.Unlock()
	var out []string
	c.got = slices.DeleteFunc(c.got, func(f crp.Frame) bool {
		if g, _ := crp.Int(f.Header, "gen"); f.Type != typ || g != gen {
			return false
		}
		s := ""
		switch typ {
		case crp.TINACK:
			s = fmt.Sprintf("%v-%v:%v", f.Header["from"], f.Header["n"], f.Header["st"])
			if f.Header["from"] == f.Header["n"] {
				s = fmt.Sprintf("%v:%v", f.Header["n"], f.Header["st"])
			}
			if code, ok := f.Header["code"]; ok {
				s += ":" + code.(string)
			}
		case crp.TSTATE:
			s = fmt.Sprint(f.Header["state"])
			if r, ok := f.Header["reason"]; ok {
				s += ":" + r.(string)
			}
		case crp.TOUT:
			for _, k := range []string{"redraw", "renew", "painted"} {
				if f.Header[k] == true {
					s += "[" + k + "]"
				}
			}
			s += string(f.Blob)
		}
		out = append(out, s)
		return true
	})
	return strings.Join(out, " ")
}

func (c *conn) size(sid string, gen int64, cols, rows int64, renew bool) {
	h := crp.Obj{"cols": cols, "rows": rows}
	if renew {
		h["renew"] = true
	}
	c.frame(crp.TSIZE, sid, gen, h, "")
}

func (b *bed) want(what, got, want string) {
	b.t.Helper()
	if got != want {
		b.t.Errorf("%s: %q, want %q", what, got, want)
	}
}

func (f *tmuxFake) typed() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	s := strings.Join(f.wrote, "|")
	f.wrote = nil
	return s
}

func (f *tmuxFake) set(g func()) { f.mu.Lock(); g(); f.mu.Unlock() }

func (f *tmuxFake) count(prefix string) (n int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, c := range f.calls {
		if strings.HasPrefix(c, prefix) {
			n++
		}
	}
	return n
}

func (f *tmuxFake) last() *clientFake {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.clients[len(f.clients)-1]
}

func (f *tmuxFake) last0() *clientFake { return f.clients[len(f.clients)-1] }

func TestOpenTypeClose(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.auto = false
		c.sub("s", 1)
		b.want("state", c.take(crp.TSTATE, 1), "attached")
		b.want("image", c.take(crp.TOUT, 1), "[painted]"+reset+"img")
		looks := b.f.count("look")
		b.want("before the ACK", c.in("k", "s", 1, "x", 0), "1:refused:E_TERM_LOCKED")
		b.want("nothing typed", b.f.typed(), "")
		if b.f.count("look") != looks {
			t.Error("tmux was asked for a key that is refused anyway")
		}
		c = b.conn("B")
		c.sub("s", 1, "other-s")
		b.want("keys", c.in("k", "s", 1, "ahoj\r", 0), "1:applied")
		b.want("typed", b.f.typed(), "ahoj Enter")
		b.want("prefix key", c.in("k", "s", 1, "\x02", 0), "2:applied")
		b.want("typed", b.f.typed(), "C-b")
		if b.f.last().written != "" {
			t.Error("a key went through the PTY")
		}
		c.frame(crp.UNSUB, "s", 1, crp.Obj{}, "")
		synctest.Wait()
		if !b.f.last().gone {
			t.Error("UNSUB left the client")
		}
		b.want("no state behind UNSUB", c.take(crp.TSTATE, 1), "attached")
	})
}

// What waited goes in one batch; an Escape ends it, the next key comes 300 ms later, a second Escape at once.
func TestBatchesAndEscape(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		hold := make(chan struct{})
		b.f.on = func(call string) {
			if call == "write" {
				<-hold
			}
		}
		c.send("k", "s", 1, "a")
		synctest.Wait()
		for _, k := range []string{"b", "c", "\r", "d"} {
			c.send("k", "s", 1, k)
		}
		b.f.set(func() { b.f.on = nil })
		close(hold)
		c.pump()
		b.want("typed", b.f.typed(), "a|bc Enter|d")
		b.want("results", c.take(crp.TINACK, 1), "1:applied 2-4:applied 5:applied")
		at := time.Now()
		b.f.on = func(call string) {
			if call == "write" {
				b.f.set(func() { b.f.wrote = append(b.f.wrote, time.Since(at).String()) })
			}
		}
		c.send("k", "s", 1, "\x1b")
		c.send("k", "s", 1, "\x1b")
		c.send("k", "s", 1, "x")
		time.Sleep(time.Second)
		b.want("typed", b.f.typed(), "0s|Escape|0s|Escape|300ms|x")
	})
}

// One input of several batches: what changes behind the first one stops the rest, and the client learns that a part is in.
func TestRestOfAnInput(t *testing.T) {
	for what, change := range map[string]func(b *bed, c *conn){
		"nothing": func(*bed, *conn) {},
		"a new image, shown": func(b *bed, c *conn) {
			c.size("s", 1, 80, 24, false)
			time.Sleep(time.Second)
			for c.ack() {
				time.Sleep(time.Millisecond)
			}
		},
		"copy-mode": func(b *bed, _ *conn) { b.f.set(func() { b.f.mode = "copy-mode" }) },
	} {
		t.Run(what, func(t *testing.T) {
			inBed(t, func(b *bed) {
				c := b.conn("A")
				c.sub("s", 1)
				first := true
				b.f.on = func(call string) {
					if call == "write" && first {
						first = false
						change(b, c)
					}
				}
				typed, result := "a Enter", "1:unknown:E_IN_PARTIAL"
				if what == "nothing" {
					typed, result = "a Enter|b", "1:applied"
				}
				b.want("result", c.in("k", "s", 1, "a\rb", 2*time.Second), result)
				b.want("typed", b.f.typed(), typed)
			})
		})
	}
}

// The terminal closes while a key is being written: no panic (two would shut the session out). What came meanwhile and is
// too old by now does not go along with a key.
func TestQueueBehindAKey(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		on := func(f func()) {
			b.f.set(func() {
				b.f.on = func(call string) {
					if call == "look" {
						b.f.set(func() { b.f.on = nil })
						f()
					}
				}
			})
		}
		on(func() { time.Sleep(700 * time.Millisecond) })
		c.send("k", "s", 1, "a")
		synctest.Wait()
		c.send("k", "s", 1, "b", 500*time.Millisecond)
		time.Sleep(time.Second)
		b.want("results", c.take(crp.TINACK, 1), "1:applied 2:refused:E_IN_EXPIRED")
		b.want("typed", b.f.typed(), "a")
		c.sub("t", 2)
		on(func() { // what attach.close leaves
			b.h.mu.Lock()
			a := b.h.last[[2]string{"A", "t"}]
			b.h.mu.Unlock()
			a.mu.Lock()
			b.h.mem.give(a.held)
			a.held, a.in, a.over = 0, nil, true
			a.mu.Unlock()
		})
		c.send("k", "t", 2, "x")
		time.Sleep(100 * time.Millisecond)
		b.mu.Lock()
		defer b.mu.Unlock()
		for _, l := range b.log {
			if strings.Contains(l, "panic") {
				t.Error(l)
			}
		}
	})
}

// Right before a key: allow-passthrough or another session under the client ends the terminal, and nothing is typed. The
// watch would see it up to a second later.
func TestLookBeforeAKey(t *testing.T) {
	for want, change := range map[string]func(s *tmuxgate.TermSession){
		"attached refused:E_TERM_TMUX": func(s *tmuxgate.TermSession) { s.Passthrough = "on" },
		"attached detached:external":   func(s *tmuxgate.TermSession) { s.Created = "6" },
	} {
		inBed(t, func(b *bed) {
			c := b.conn("A")
			c.sub("s", 1)
			time.Sleep(100 * time.Millisecond) // behind a look of the watch
			b.f.set(func() { change(b.f.ses["s"]) })
			b.want("key", c.in("k", "s", 1, "x", 0), "1:refused:E_TERM_GEN")
			b.want("typed", b.f.typed(), "")
			b.want("state", c.take(crp.TSTATE, 1), want)
		})
	}
}

// Stop returns when the tmux clients are closed, and waits 3 s at the most. (One client: synctest
// stands still when a second one waits for the mutex of the first.)
func TestStopClosesTheClients(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		slow := time.Second
		b.f.set(func() {
			b.f.on = func(call string) {
				if call == "close" {
					time.Sleep(slow)
				}
			}
		})
		at := time.Now()
		b.h.Stop(crp.EShutdown)
		b.h.mu.Lock()
		open := b.h.open
		b.h.mu.Unlock()
		if d := time.Since(at); d != time.Second || open != 0 {
			t.Errorf("Stop took %v and left %d clients", d, open)
		}
		b.h.Resume()
		slow = time.Minute
		c.sub("s", 2)
		at = time.Now()
		b.h.Stop(crp.EShutdown)
		if d := time.Since(at); d != stopWait {
			t.Error("Stop took", d)
		}
	})
}

// A session that got another name keeps its terminal, also through a new tmux client: that one goes by $N.
func TestRenamedSession(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() {
			b.f.ses["new"], b.f.mute = b.f.ses["s"], true
			b.f.clients[0].sid = "new"
			b.f.ses["s"] = &tmuxgate.TermSession{Key: tmuxgate.SessionKey{Pid: 7, Start: "1", ID: "$5"}, Pane: "%5", Passthrough: "off"}
		})
		c.size("s", 1, 80, 24, false)
		time.Sleep(2 * time.Second)
		c.pump()
		b.want("state", c.take(crp.TSTATE, 1), "attached")
		if n := b.f.last().sid; n != "new" || b.f.count("open") != 2 {
			t.Errorf("%d clients, the last one on %s", b.f.count("open"), n)
		}
		b.want("key", c.in("k", "s", 1, "x", 0), "1:applied")
	})
}

// The session is one lane with in.once: it is waited for till exp, and kept for 300 ms behind an Escape, also when the
// input behind the Escape was refused or the terminal closed.
func TestLane(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.sub("t", 2)
		key := b.f.ses["s"].Key
		free, _ := b.h.turns.Acquire(key, 0)
		c.send("k", "s", 1, "x", time.Second)
		b.want("another session", c.in("k", "t", 2, "y", 0), "1:applied")
		time.Sleep(time.Second)
		b.want("busy", c.take(crp.TINACK, 1), "1:refused:E_BUSY")
		free()
		b.f.typed()
		for i, end := range []func(gen int64){
			func(gen int64) { c.send("k", "s", gen, "\x1b[") },
			func(gen int64) { c.send("p", "s", gen, "\xff") },
			func(gen int64) { c.frame(crp.UNSUB, "s", gen, crp.Obj{}, "") },
		} {
			gen := int64(10 + i)
			c.sub("s", gen)
			at := time.Now()
			b.want("escape", c.in("k", "s", gen, "\x1b", 0), "1:applied")
			end(gen)
			free, ok := b.h.turns.Acquire(key, time.Second)
			if d := time.Since(at); !ok || d != escHold {
				t.Errorf("case %d: free after %v", i, d)
			}
			free()
		}
	})
}

// The check right before the write: nothing is typed, and copy-mode is left once for the next key.
func TestPaneNotReady(t *testing.T) {
	inBed(t, func(b *bed) {
		for i, tc := range []struct {
			set  func()
			want string
		}{
			{func() { b.f.look.Dead = true }, "E_TERM_PANE"}, {func() { b.f.look.Off = true }, "E_TERM_PANE"},
			{func() { b.f.look.Sync = true }, "E_TERM_PANE"}, {func() { b.f.mode = "copy-mode" }, "E_TERM_SCROLL"},
			{func() { b.f.mode = "view-mode" }, "E_TERM_SCROLL"}, {func() { b.f.mode = "tree-mode" }, "E_PANE_MODE"},
			{func() { b.f.refuse = true }, "E_TERM_PANE"},
		} {
			c := b.conn(fmt.Sprint("c", i))
			c.sub("s", 1)
			n := b.f.count("cancel %0")
			b.f.set(tc.set)
			b.want("key", c.in("k", "s", 1, "x", 0), "1:refused:"+tc.want)
			b.want("typed", b.f.typed(), "")
			if got := b.f.count("cancel %0") - n; (got == 1) != (tc.want == "E_TERM_SCROLL") {
				t.Errorf("%s: cancelled %d times", tc.want, got)
			}
			b.want("behind it", c.in("k", "s", 1, "y", 0), "2:refused:E_TERM_HALT")
			b.f.set(func() { b.f.look, b.f.mode, b.f.refuse = tmuxgate.TermClient{}, "", false })
			c.size("s", 1, 80, 24, true)
			time.Sleep(time.Second)
			c.pump()
			b.want("after renew", c.in("k", "s", 1, "z", 0), "3:applied")
			b.want("typed", b.f.typed(), "z")
		}
	})
}

// A write tmux did not confirm is unknown and its buffer is deleted.
func TestWriteFails(t *testing.T) {
	inBed(t, func(b *bed) {
		for i, tc := range []struct {
			err  error
			want string
		}{{tmuxgate.ErrTimeout, "E_TIMEOUT"}, {errors.New("x"), "E_IN_PARTIAL"}} {
			c := b.conn(fmt.Sprint(i))
			c.sub("s", 1)
			b.f.set(func() { b.f.writeErr, b.f.bufs = tc.err, nil })
			c.send("k", "s", 1, "a")
			b.want("key", c.in("k", "s", 1, "b", 0), "1-2:unknown:"+tc.want)
			b.f.set(func() { b.f.writeErr = nil })
			if len(b.f.bufs) != 1 {
				t.Error("buffers deleted:", b.f.bufs)
			}
		}
		// what waited behind it is refused without asking tmux, which would also end somebody's copy-mode
		q := b.conn("queued")
		q.sub("s", 1)
		b.f.set(func() {
			b.f.writeErr = errors.New("x")
			b.f.on = func(call string) {
				if call == "write" {
					time.Sleep(time.Second)
				}
			}
		})
		q.send("k", "s", 1, "a")
		synctest.Wait()
		q.send("k", "s", 1, "b")
		b.f.set(func() { b.f.mode = "copy-mode" })
		time.Sleep(time.Second)
		b.want("queued", q.take(crp.TINACK, 1), "1:unknown:E_IN_PARTIAL 2:refused:E_TERM_HALT")
		if b.f.count("cancel") != 0 {
			t.Error("copy-mode was ended for a refused key")
		}
		b.f.set(func() { b.f.mode, b.f.writeErr, b.f.on = "", nil, nil })
		// the second batch of one input: part of it is in the pane, so it is never "refused"
		c := b.conn("part")
		c.sub("s", 1)
		n := 0
		b.f.set(func() {
			b.f.on = func(call string) {
				if n++; call == "write" && n > 2 {
					b.f.set(func() { b.f.refuse = true })
				}
			}
		})
		b.want("second batch", c.in("k", "s", 1, "a\rb", 0), "1:unknown:E_IN_PARTIAL")
		b.f.set(func() { b.f.on = nil })
		b.want("typed", b.f.typed(), "a Enter")
	})
}

// A client that does not ACK: 48 KiB, then its output is dropped and it gets a new image; keys wait for that one.
func TestSlowClientGetsANewImage(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.auto = false
		c.take(crp.TOUT, 1)
		for range 40 {
			b.f.last().out <- []byte(strings.Repeat("x", 8000))
		}
		synctest.Wait()
		if n := len(strings.ReplaceAll(c.take(crp.TOUT, 1), " ", "")); n != window {
			t.Fatal("sent", n)
		}
		time.Sleep(time.Minute)
		if b.f.last().winch != 0 {
			t.Fatal("SIGWINCH before the client had it all")
		}
		c.b.t.Helper()
		c.tab.Ack(crp.Obj{"s": map[string]any{"gen": int64(1), "o": int64(window) + c.o[1]}})
		b.want("image", c.take(crp.TOUT, 1), "[redraw][painted]"+modePrefix+"\x1b[1;1H\x1b[1;24ragain")
		b.want("locked", c.in("k", "s", 1, "x", 0), "1:refused:E_TERM_LOCKED")
	})
}

// The size changes while a flood holds back the image: SIGWINCH goes out for the last size, and only when tmux knows it.
func TestImageIsOfTheLastSize(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		time.Sleep(time.Second)
		c.auto = false
		c.take(crp.TOUT, 1)
		for range 40 {
			b.f.last().out <- []byte(strings.Repeat("x", 8000))
		}
		synctest.Wait()
		c.take(crp.TOUT, 1)
		c.size("s", 1, 60, 20, false)
		c.size("s", 1, 100, 30, false)
		b.f.set(func() { b.f.calls, b.f.dims = nil, [2]int{80, 24} })
		c.tab.Ack(crp.Obj{"s": map[string]any{"gen": int64(1), "o": int64(window) + c.o[1]}})
		time.Sleep(seekMax / 2)
		if b.f.count("size 100x30") != 1 || b.f.count("size") != 1 || b.f.count("winch") != 0 {
			t.Fatal("before tmux knows the size:", b.f.calls)
		}
		b.f.set(func() { b.f.dims = [2]int{} })
		time.Sleep(sizeWait)
		b.want("image", c.take(crp.TOUT, 1), "[redraw][painted]"+modePrefix+"\x1b[1;1H\x1b[1;30ragain")
		c.auto = true
		o := int64(window) + c.o[1] + int64(len(modePrefix+"\x1b[1;1H\x1b[1;30ragain"))
		c.tab.Ack(crp.Obj{"s": map[string]any{"gen": int64(1), "o": o}})
		b.want("key", c.in("k", "s", 1, "x", 0), "1:applied")
		if b.f.count("winch") != 1 {
			t.Error("images:", b.f.count("winch"))
		}
		// tmux never tells the new size: SIGWINCH says it again, the terminal does not stay locked
		b.f.set(func() { b.f.dims = [2]int{80, 24} })
		c.size("s", 1, 90, 25, false)
		c.size("s", 1, 90, 25, false)
		time.Sleep(time.Second)
		c.pump()
		b.want("key", c.in("k", "s", 1, "y", 0), "2:applied")
		if b.f.count("winch") != 2 {
			t.Error("images:", b.f.count("winch"))
		}
		// a size that comes right behind another one and its request: one image, of the last
		b.f.set(func() { b.f.dims, b.f.calls = [2]int{}, nil })
		c.take(crp.TOUT, 1)
		c.size("s", 1, 95, 26, false)
		c.size("s", 1, 95, 26, false)
		time.Sleep(resizeGap / 2)
		c.size("s", 1, 96, 27, false)
		time.Sleep(time.Second)
		c.pump()
		b.want("image", c.take(crp.TOUT, 1), "[redraw][painted]"+modePrefix+"\x1b[1;1H\x1b[1;27ragain")
	})
}

// tmux swallows a SIGWINCH: one new client within 300 ms, no message to the client; no image at all ends the terminal.
func TestSwallowedWinch(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.take(crp.TOUT, 1)
		c.take(crp.TSTATE, 1)
		b.f.set(func() { b.f.mute = true })
		first := b.f.last()
		time.Sleep(time.Second)
		c.size("s", 1, 80, 24, false)
		time.Sleep(seekMax)
		c.pump()
		if b.f.count("open") != 2 || !first.gone {
			t.Fatal(b.f.count("open"), "clients")
		}
		b.want("image", c.take(crp.TOUT, 1), "[redraw][painted]"+reset+"img")
		b.want("state", c.take(crp.TSTATE, 1), "")
		b.want("key", c.in("k", "s", 1, "x", 0), "1:applied")
		if m, _ := os.ReadFile(filepath.Join(b.h.paths.CR, "clients", "dev-s")); string(m) != b.f.last().tty {
			t.Errorf("marker %q", m)
		}
		b.f.set(func() { b.f.blank = true })
		c.size("s", 1, 80, 24, false)
		time.Sleep(imageMax + redrawGap)
		b.want("state", c.take(crp.TSTATE, 1), "refused:E_TERM_IMAGE")
	})
}

// Another pane becomes active: no key may land in it until its image was ACKed.
func TestPaneChange(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() { b.f.ses["s"].Pane = "%9" })
		b.want("at once", c.in("k", "s", 1, "x", 0), "1:refused:E_TERM_PANE")
		time.Sleep(time.Second)
		c.pump()
		c.size("s", 1, 80, 24, true)
		time.Sleep(time.Second)
		c.pump()
		b.want("on its image", c.in("k", "s", 1, "y", 0), "2:applied")
		// the watch finds it without a key
		c.take(crp.TOUT, 1)
		b.f.set(func() { b.f.ses["s"].Pane = "%8" })
		time.Sleep(1500 * time.Millisecond)
		c.pump()
		if s := c.take(crp.TOUT, 1); !strings.HasPrefix(s, "[redraw]") {
			t.Errorf("no new image: %q", s)
		}
		b.want("on its image", c.in("k", "s", 1, "z", 0), "3:applied")
		b.want("typed", b.f.typed(), "y|z")
	})
}

func TestEnds(t *testing.T) {
	inBed(t, func(b *bed) {
		for i, tc := range []struct {
			end  func(c *clientFake)
			want string
		}{
			{func(c *clientFake) { c.Close() }, "detached:external"},
			{func(c *clientFake) { b.f.set(func() { c.key = &tmuxgate.SessionKey{Pid: 7, ID: "$99"} }) }, "detached:external"},
			{func(c *clientFake) { b.f.set(func() { b.f.ses["s"].Passthrough = "on" }) }, "refused:E_TERM_TMUX"},
			{func(c *clientFake) { b.f.set(func() { b.f.ses["s"].Passthrough = "all" }) }, "refused:E_TERM_TMUX"},
			{func(c *clientFake) { b.f.set(func() { b.f.ses["s"].Key.ID = "$5" }); c.Close() }, "gone:ended"},
			{func(c *clientFake) {
				b.f.set(func() {
					b.f.ses["s"].Key.Pid = 8
					b.f.ses["t"].Key.Pid = 8
				})
				c.Close()
			}, "gone:server-changed"},
			{func(c *clientFake) { b.f.set(func() { b.f.lookErr = errors.New("x") }); c.Close() }, "refused:E_TMUX_SOCKET"},
		} {
			c := b.conn(fmt.Sprint(i))
			c.sub("s", 1)
			tc.end(b.f.last())
			time.Sleep(1500 * time.Millisecond)
			b.want(fmt.Sprint("case ", i), c.take(crp.TSTATE, 1), "attached "+tc.want)
			b.f.set(func() { b.f.ses["s"].Passthrough, b.f.lookErr = "off", nil })
		}
	})
}

// tmux that does not answer proves nothing: the terminal lives, a key waits until exp.
func TestSilentTmux(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() {
			b.f.lookErr = tmuxgate.ErrTimeout
			b.f.on = func(call string) {
				if call == "look" {
					time.Sleep(2 * time.Second)
				}
			}
		})
		b.want("key", c.in("k", "s", 1, "x", 7*time.Second), "1:refused:E_IN_EXPIRED")
		for range 30 {
			time.Sleep(time.Second)
			if time.Since(b.h.Heartbeat()) > 4*time.Second {
				t.Fatal("the watch stands still")
			}
		}
		b.want("state", c.take(crp.TSTATE, 1), "attached")
	})
}

func TestRefusedAtStart(t *testing.T) {
	inBed(t, func(b *bed) {
		for i, tc := range []struct {
			set  func()
			want string
		}{
			{func() { b.f.guard = errors.New("x") }, "E_TMUX_SOCKET"}, {func() { delete(b.f.ses, "s") }, "E_NO_SESSION"},
			{func() { b.f.ses["s"].Version = "3.6" }, "E_TERM_TMUX"}, {func() { b.f.ses["s"].DetachOnDestroy = "off" }, "E_TERM_TMUX"},
			{func() { b.f.ses["s"].Passthrough = "on" }, "E_TERM_TMUX"}, {func() { b.f.free = minFreePTY - 1 }, "E_BUSY"},
		} {
			old := *b.f.ses["s"]
			b.f.set(tc.set)
			c := b.conn(fmt.Sprint(i))
			c.sub("s", 1)
			b.want("state", c.take(crp.TSTATE, 1), "refused:"+tc.want)
			b.f.set(func() { b.f.guard, b.f.free, b.f.ses["s"] = nil, minFreePTY, &old })
		}
		if b.f.count("open") != 0 {
			t.Error("a client was started")
		}
	})
}

// 8 of a connection, 16 of all, and 10 starts a second; a gen replaced while it waits never starts.
func TestAttachLimits(t *testing.T) {
	inBed(t, func(b *bed) {
		for i := range 40 {
			b.f.ses[fmt.Sprint(i)] = &tmuxgate.TermSession{Key: tmuxgate.SessionKey{Pid: 7, ID: fmt.Sprintf("$1%d", i)}, Version: "3.5a", Pane: "%1",
				Passthrough: "off", DetachOnDestroy: "on"}
		}
		a := b.conn("A")
		for i := range 9 {
			a.sub(fmt.Sprint(i), int64(i+1))
		}
		b.want("the ninth", a.take(crp.TSTATE, 9), "refused:E_BUSY")
		b.want("the eighth", a.take(crp.TSTATE, 8), "attached")
		x, y := b.conn("B"), b.conn("C")
		for i := range 8 {
			x.sub(fmt.Sprint(10+i), int64(i+1))
		}
		y.sub("30", 1)
		b.want("the seventeenth", y.take(crp.TSTATE, 1), "refused:E_BUSY")
		a.tab.Close()
		time.Sleep(2 * time.Second)
		n := b.f.count("open")
		for g := range 25 {
			y.sub("30", int64(g+2))
		}
		if got := b.f.count("open") - n; got != maxStarts {
			t.Error("starts at once:", got)
		}
		time.Sleep(1100 * time.Millisecond)
		y.pump()
		if got := b.f.count("open") - n; got != maxStarts+1 {
			t.Error("starts after a second:", got)
		}
		b.want("the last one", y.take(crp.TSTATE, 26), "attached")
	})
}

// A tab opened again and again: the ones being closed hold no place, and a listed ghost on the same tty is not the client.
func TestReopen(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		b.f.reuse = true
		b.f.ses["s"].Key.ID = "$8"
		c.sub("s", 1)
		b.f.set(func() { b.f.last0().key = &tmuxgate.SessionKey{Pid: 7, ID: "$99"} })
		h := crp.Obj{"cols": int64(80), "rows": int64(24), "marker": "m"}
		for g := range int64(20) {
			c.frame(crp.SUB, "s", g+2, h, "")
		}
		time.Sleep(4 * time.Second)
		c.pump()
		b.want("the last one", c.take(crp.TSTATE, 21), "attached")
		b.want("key", c.in("k", "s", 21, "x", 0), "1:applied")
	})
}

// Between the change of the pane and the ACK of its image nothing goes in: neither while the client is behind and the image
// cannot start, nor by the ACK of an image that was on its way for the old pane.
func TestPaneChangeOnASlowLink(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.auto = false
		b.f.last().out <- []byte("not acknowledged")
		b.f.set(func() { b.f.ses["s"].Pane = "%9" })
		time.Sleep(3 * time.Second)
		if b.f.last().winch != 0 {
			t.Fatal("the client is behind")
		}
		b.want("no image yet", c.in("k", "s", 1, "x", 0), "1:refused:E_TERM_PANE")
		c.auto = true
		c.size("s", 1, 80, 24, true)
		time.Sleep(time.Second)
		c.pump()
		b.want("its image", c.in("k", "s", 1, "y", 0), "2:applied")

		time.Sleep(time.Second)
		b.f.set(func() { b.f.mute = true })
		c.size("s", 1, 80, 24, false)
		synctest.Wait()
		b.f.set(func() { b.f.ses["s"].Pane = "%8" })
		b.want("found", c.in("m", "s", 1, "\x1b[<64;1;1M", 0), "3:refused:E_TERM_PANE")
		n := b.f.last().winch
		b.f.last().image("old pane")
		c.pump()
		b.want("the image of the old pane", c.in("m", "s", 1, "\x1b[<64;1;1M", 0), "4:refused:E_TERM_PANE")
		b.f.set(func() { b.f.mute = false })
		time.Sleep(redrawGap)
		c.pump()
		if b.f.last().winch != n+1 {
			t.Error("no second image")
		}
		b.want("the image of the new one", c.in("k", "s", 1, "z", 0), "5:applied")
	})
}

// The new client of a tab starts when the old one is closed: tmux would tell the size of two.
func TestOldClientClosesFirst(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		old := b.f.last()
		b.f.set(func() {
			b.f.on = func(call string) {
				if call == "close" {
					time.Sleep(200 * time.Millisecond)
				}
				if call == "open s" {
					b.f.mu.Lock()
					defer b.f.mu.Unlock()
					if !old.gone {
						t.Error("two clients")
					}
				}
			}
		})
		c.sub("s", 2)
		time.Sleep(time.Second)
		c.pump()
		b.want("state", c.take(crp.TSTATE, 2), "attached")
	})
}

// A panic ends its own terminal, names no content, gives the session back; the second one shuts the session out.
func TestPanic(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("t", 1)
		boom := func(call string) func(string) {
			return func(x string) {
				if x == call {
					panic("tajne")
				}
			}
		}
		c.sub("s", 2)
		b.f.set(func() { b.f.on = boom("write") })
		b.want("key", c.in("k", "s", 2, "x", 0), "1:unknown:E_IN_PARTIAL")
		b.f.set(func() { b.f.on = nil })
		b.want("state", c.take(crp.TSTATE, 2), "attached refused:E_TERM_FAULT")
		b.want("the other one", c.in("k", "t", 1, "x", 0), "1:applied")
		if free, ok := b.h.turns.Acquire(b.f.ses["s"].Key, 0); !ok {
			t.Error("the session is still held")
		} else {
			free()
		}
		time.Sleep(faultWindow - time.Second)
		c.sub("s", 3)
		b.f.set(func() { b.f.on = boom("size 90x24") })
		c.size("s", 3, 90, 24, false)
		synctest.Wait()
		b.f.set(func() { b.f.on = nil })
		b.want("state", c.take(crp.TSTATE, 3), "attached refused:E_TERM_FAULT")
		time.Sleep(time.Hour)
		c.sub("s", 4)
		b.want("shut out", c.take(crp.TSTATE, 4), "refused:E_TERM_FAULT")
		b.want("the other one", c.in("k", "t", 1, "y", 0), "2:applied")
		b.mu.Lock()
		defer b.mu.Unlock()
		if s := strings.Join(b.log, "\n"); strings.Count(s, "term-panic") != 2 || strings.Contains(s, "tajne") {
			t.Error(s)
		}
	})
	inBed(t, func(b *bed) { // 10 minutes apart: no quarantine; a panic of the watch neither
		for g := range int64(3) {
			b.h.fault(b.f.ses["s"].Key, "x")
			if b.h.quarantined(b.f.ses["s"].Key) {
				t.Fatal(g)
			}
			time.Sleep(faultWindow)
		}
		tk := b.f.ses["t"].Key
		b.h.fault(tk, "x")
		b.h.fault(tk, "x")
		time.Sleep(time.Hour)
		if b.h.fault(tk, "x"); !b.h.quarantined(tk) {
			t.Error("a further fault ended the quarantine")
		}
		b.conn("A").sub("s", 1)
		b.f.set(func() { b.f.on = func(string) { panic(1) } })
		time.Sleep(3 * time.Second)
		b.f.set(func() { b.f.on = nil })
		time.Sleep(time.Second)
		if time.Since(b.h.Heartbeat()) > time.Second {
			t.Error("the watch is dead")
		}
	})
}

// Off: no new input or terminal at once; Stop waits for the write that runs, and its result still goes out.
func TestStop(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		b.f.set(func() {
			b.f.on = func(call string) {
				if call == "write" {
					time.Sleep(700 * time.Millisecond)
				}
			}
		})
		c.send("k", "s", 1, "x")
		synctest.Wait()
		c.send("k", "s", 1, "y")
		at := time.Now()
		b.h.Stop(crp.EOff)
		if d := time.Since(at); d != 700*time.Millisecond {
			t.Error("Stop took", d)
		}
		b.want("results", c.take(crp.TINACK, 1), "1:applied 2:refused:E_OFF")
		b.want("state", c.take(crp.TSTATE, 1), "attached refused:E_OFF")
		c.sub("s", 2)
		b.want("while off", c.take(crp.TSTATE, 2), "refused:E_OFF")
		b.h.Resume()
		c.sub("s", 3)
		b.want("after", c.take(crp.TSTATE, 3), "attached")
		b.f.set(func() {
			b.f.on = func(call string) {
				if call == "write" {
					time.Sleep(time.Minute)
				}
			}
		})
		c.send("k", "s", 3, "x")
		synctest.Wait()
		at = time.Now()
		b.h.Stop(crp.EShutdown)
		if d := time.Since(at); d != stopWait {
			t.Error("Stop does not wait 3 s", d)
		}
		b.f.set(func() { b.f.on = nil })
	})
}

// quiet: no say in the size, no marker, until the first key; mouse, replies and ACKs do not take the window.
func TestQuiet(t *testing.T) {
	inBed(t, func(b *bed) {
		marker := filepath.Join(b.h.paths.CR, "clients", "dev-s")
		os.MkdirAll(filepath.Dir(marker), 0o700)
		os.WriteFile(marker, []byte("/dev/pts/1\n"), 0o600)
		c := b.conn("A")
		c.sub("s", 1, "quiet")
		cl := b.f.last()
		c.in("m", "s", 1, "\x1b[<64;1;1M", 0)
		if m, _ := os.ReadFile(marker); !cl.ignore || string(m) != "/dev/pts/1\n" || cl.winch != 0 {
			t.Fatalf("%v %q", cl.ignore, m)
		}
		b.f.set(func() { b.f.mode = "copy-mode" })
		c.in("k", "s", 1, "x", 0)
		if !cl.ignore {
			t.Fatal("a refused key took the window")
		}
		b.f.set(func() { b.f.mode = "" })
		c.size("s", 1, 80, 24, true)
		time.Sleep(time.Second)
		c.pump()
		n := cl.winch
		c.in("k", "s", 1, "x", 0)
		if m, _ := os.ReadFile(marker); cl.ignore || string(m) != cl.tty || cl.winch != n+1 {
			t.Fatalf("%v %q %d", cl.ignore, m, cl.winch-n)
		}
		c.in("k", "s", 1, "y", 0)
		if cl.winch != n+1 || b.f.count("detach") != 0 {
			t.Fatal("every key redraws, or somebody was detached")
		}
	})
}

// SIGWINCH waits for the size also when only the columns or only the rows are new.
func TestImageWaitsForColumnsAndRows(t *testing.T) {
	for _, to := range [][2]int64{{100, 24}, {80, 30}} {
		inBed(t, func(b *bed) {
			c := b.conn("A")
			c.sub("s", 1)
			time.Sleep(time.Second)
			b.f.set(func() { b.f.calls, b.f.dims = nil, [2]int{80, 24} })
			c.size("s", 1, to[0], to[1], false)
			c.size("s", 1, to[0], to[1], false)
			time.Sleep(seekMax / 2)
			if b.f.count("size") != 1 || b.f.count("winch") != 0 {
				t.Fatal(to, "before tmux knows the size:", b.f.calls)
			}
			b.f.set(func() { b.f.dims = [2]int{} })
			time.Sleep(sizeWait)
			if b.f.count("winch") != 1 {
				t.Fatal(to, "tmux knows the size:", b.f.calls)
			}
			c.pump()
		})
	}
}

// A forced redraw must not take the window of a device that took it: ignore-size goes out before the SIGWINCH.
func TestRedrawLeavesTheWindow(t *testing.T) {
	for _, win := range [][2]int{{200, 50}, {200, 23}, {80, 50}} {
		inBed(t, func(b *bed) {
			c := b.conn("A")
			c.sub("s", 1)
			cl := b.f.last()
			time.Sleep(time.Second)
			c.size("s", 1, 80, 24, false)
			synctest.Wait()
			if cl.ignore {
				t.Fatal("its own window")
			}
			c.pump()
			time.Sleep(time.Second)
			b.f.set(func() { cl.win, b.f.calls = win, nil })
			c.size("s", 1, 80, 24, false)
			synctest.Wait()
			i, j := slices.Index(b.f.calls, "ignore "+cl.tty+" true"), slices.Index(b.f.calls, "winch "+cl.tty)
			if i < 0 || j < i {
				t.Fatal(win, b.f.calls)
			}
			c.pump()
			c.in("k", "s", 1, "x", 0)
			if cl.ignore {
				t.Fatal("typing did not take the window")
			}
		})
	}
}

// The marker names the client to detach: only a plain file, with a tty only, of this session, not of another device.
func TestMarker(t *testing.T) {
	inBed(t, func(b *bed) {
		dir := filepath.Join(b.h.paths.CR, "clients")
		os.MkdirAll(dir, 0o700)
		m := filepath.Join(dir, "dev-s")
		other, _ := b.f.Open("$0", 80, 24, false)
		wrong, _ := b.f.Open("$1", 80, 24, false)
		live := b.conn("L")
		live.sub("s", 1, "live-s")
		gen := int64(0)
		c := b.conn("A")
		try := func(what string) {
			t.Helper()
			n := b.f.count("detach")
			gen++
			c.sub("s", gen)
			if strings.HasSuffix(what, "!") != (b.f.count("detach") == n+1) {
				t.Errorf("%s: detached %d", what, b.f.count("detach")-n)
			}
			if x, err := os.ReadFile(m); err != nil || string(x) != b.f.last().tty {
				t.Errorf("%s: marker %q %v", what, x, err)
			}
			if st, err := os.Lstat(m); err != nil || !st.Mode().IsRegular() || st.Mode().Perm() != 0o600 {
				t.Errorf("%s: %v", what, st)
			}
			c.frame(crp.UNSUB, "s", gen, crp.Obj{}, "")
			synctest.Wait()
			if err := os.Rename(m, filepath.Join(dir, "old")); err != nil {
				t.Fatal(err)
			}
		}
		put := func(s string) { os.WriteFile(m, []byte(s), 0o600) }
		// tmux does not answer in time once, on a loaded box: the client is found all the same
		slow, _ := b.f.Open("$0", 80, 24, false)
		put(slow.TTY() + "\n")
		looks := 0
		b.f.set(func() {
			b.f.on = func(s string) {
				if s == "look" {
					looks++
					b.f.set(func() { b.f.lookErr = map[bool]error{true: tmuxgate.ErrTimeout}[looks == 1] })
				}
			}
		})
		try("a slow tmux!")
		b.f.set(func() { b.f.on, b.f.lookErr = nil, nil })
		put(other.TTY() + "\n\n")
		try("two newlines")
		put("x" + other.TTY())
		try("not a tty")
		put(wrong.TTY())
		try("another session")
		put(live.b.f.find(clientOf(b, "L")).tty)
		try("another device")
		put(other.TTY())
		target := filepath.Join(dir, "target")
		os.Rename(m, target)
		testenv.SafeSymlink(t, target, m)
		try("a link")
		if x, _ := os.ReadFile(target); string(x) != other.TTY() {
			t.Errorf("wrote through the link: %q", x)
		}
		if err := syscall.Mkfifo(m, 0o600); err != nil {
			t.Fatal(err)
		}
		try("a FIFO")
		put(other.TTY() + "\n")
		try("the old client!")
		if !other.(*clientFake).gone || wrong.(*clientFake).gone {
			t.Error("the wrong client")
		}
		wrong.Close()
		if es, _ := filepath.Glob(filepath.Join(dir, ".*")); len(es) != 0 {
			t.Error("left:", es)
		}
	})
}

func clientOf(b *bed, conn string) string {
	b.h.mu.Lock()
	defer b.h.mu.Unlock()
	for g, a := range b.h.all {
		if g.Conn == conn {
			return a.client().TTY()
		}
	}
	return ""
}

func TestPaste(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		renew := func(gen int64) {
			c.size("s", gen, 80, 24, true)
			time.Sleep(time.Second)
			c.pump()
		}
		c.sub("s", 1)
		c.send("p", "s", 1, "a\r\n\x1b[20", "more")
		time.Sleep(pasteGap - 1)
		c.send("p", "s", 1, "1~\xc5", "more")
		time.Sleep(pasteGap - 1)
		b.want("one answer", c.in("p", "s", 1, "\xbeb", 0), "1-3:applied")
		b.want("typed", b.f.typed(), "<a\r\nžb>")
		b.want("only marks", c.in("p", "s", 1, "\x1b[201~", 0), "4:applied")
		b.want("typed", b.f.typed(), "")
		b.want("utf8", c.in("p", "s", 1, "\xff", 0), "5:refused:E_IN_UTF8")
		renew(1)
		c.send("p", "s", 1, "a", "more")
		time.Sleep(pasteGap)
		b.want("no end", c.take(crp.TINACK, 1), "6:refused:E_IN_EXPIRED")
		c.send("p", "s", 1, "a", "more")
		b.want("its rest", c.in("k", "s", 1, "x", 0), "7:refused:E_TERM_HALT 8:refused:E_TERM_HALT")
		renew(1)
		for range 16 {
			c.send("p", "s", 1, "a", "more")
			time.Sleep(1900 * time.Millisecond)
		}
		if s := c.take(crp.TINACK, 1); !strings.HasPrefix(s, "9-24:refused:E_IN_EXPIRED") {
			t.Error("30 s:", s)
		}
		piece := strings.Repeat("p", crp.MaxTermBlob)
		c.sub("s", 2)
		for range 63 {
			c.send("p", "s", 2, piece, "more")
		}
		b.want("1 MiB", c.in("p", "s", 2, piece, 0), "1-64:applied")
		b.want("typed", b.f.typed(), "<"+strings.Repeat(piece, 64)+">")
		for range 64 {
			c.send("p", "s", 2, piece, "more")
		}
		b.want("over 1 MiB", c.in("p", "s", 2, "x", 0), "65-129:refused:E_IN_SIZE")
		b.want("typed", b.f.typed(), "")
	})
}

// 64 KiB of waiting keys, 24 MiB of all; what has no room is refused in its turn, Ctrl-C always has.
func TestInputLimits(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		free, _ := b.h.turns.Acquire(b.f.ses["s"].Key, 0)
		piece := strings.Repeat("k", crp.MaxTermBlob)
		for range 4 {
			c.send("k", "s", 1, piece)
		}
		synctest.Wait()
		if n := b.h.mem.used.Load(); n != maxKeys {
			t.Error("counted", n)
		}
		c.send("k", "s", 1, "x")
		c.send("k", "s", 1, "\x03")
		free()
		c.pump()
		b.want("results", c.take(crp.TINACK, 1), "1-4:applied 5:refused:E_BUSY 6:applied")
		b.f.typed()
		c.size("s", 1, 80, 24, true)
		time.Sleep(time.Second)
		c.pump()
		b.h.mem.take(24<<20 - 10)
		b.want("no memory", c.in("p", "s", 1, "01234567890", 0), "7:refused:E_BUSY")
		b.h.mem.give(24<<20 - 10)
	})
}

// Ctrl-C passes the stop; its neighbours do not go with it.
func TestCtrlC(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.in("k", "s", 1, "\x1b[", 0)
		c.send("k", "s", 1, "a")
		c.send("k", "s", 1, "\x03")
		b.want("results", c.in("k", "s", 1, "b", 0), "2:refused:E_TERM_HALT 3:applied 4:refused:E_TERM_HALT")
		b.want("typed", b.f.typed(), "C-c")
	})
}

// The order of the refusals: expired, shape, then the lock.
func TestRefusalOrder(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.auto = false
		for i, tc := range []struct {
			k, blob string
			exp     time.Duration
			want    string
		}{
			{"k", "a", time.Second, "E_TERM_LOCKED"}, {"k", "\x1b[", time.Second, "E_IN_UNSUPPORTED"}, {"k", "\xff", time.Second, "E_IN_UTF8"},
			{"k", "a", -time.Second, "E_IN_EXPIRED"}, {"k", "\xff", -time.Second, "E_IN_EXPIRED"}, {"m", "x", time.Second, "E_IN_UNSUPPORTED"},
			{"m", "\x1b[<0;1;1M", time.Second, "E_TERM_LOCKED"}, {"r", "x", time.Second, "E_IN_UNSUPPORTED"},
			{"r", "x", -time.Second, "E_IN_EXPIRED"}, {"p", "x", -time.Second, "E_IN_EXPIRED"},
		} {
			gen := int64(i + 1)
			if i%8 == 7 {
				time.Sleep(time.Second)
			}
			c.sub("s", gen)
			b.want(tc.k+tc.blob, c.in(tc.k, "s", gen, tc.blob, 0, tc.exp), "1:refused:"+tc.want)
		}
	})
}

func TestMouseAndReplies(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		cl := b.f.last()
		b.want("wheel", c.in("m", "s", 1, "\x1b[<64;5;5M", 0), "1:applied")
		b.f.set(func() { b.f.mode = "copy-mode" })
		b.want("wheel in copy-mode", c.in("m", "s", 1, "\x1b[<64;5;5M", 0), "2:applied")
		if b.f.count("cancel") != 0 || b.f.count("drained") != 2 {
			t.Error("the mouse left copy-mode, or tmux was not waited for")
		}
		b.f.set(func() { b.f.mode = "" })
		b.want("status line", c.in("m", "s", 1, "\x1b[<0;5;24M", 0), "3:refused:E_IN_UNSUPPORTED")
		b.f.set(func() { b.f.mouse = mouse35a + "root MouseDown3Pane run-shell x\n" })
		b.want("foreign binding", c.in("m", "s", 1, "\x1b[<0;5;5M", 0), "4:refused:E_IN_UNSUPPORTED")
		b.f.set(func() { b.f.mouse = mouse35a })
		b.want("no stop behind a mouse", c.in("k", "s", 1, "x", 0), "5:applied")
		written := cl.written
		b.want("reply nobody asked for", c.in("r", "s", 1, "\x1b[?1;2c", 0), "6:refused:E_IN_UNSUPPORTED")
		cl.out <- []byte("\x1b[c")
		c.pump()
		b.want("reply", c.in("r", "s", 1, "\x1b[?1;2c", 0), "7:applied")
		b.want("PTY", cl.written, written+"\x1b[?1;2c")
		// the click makes another pane the active one: found without waiting for the watch
		b.f.set(func() {
			b.f.on = func(call string) {
				if call == "drained" {
					b.f.set(func() { b.f.ses["s"].Pane = "%7" })
				}
			}
		})
		c.take(crp.TOUT, 1)
		c.send("m", "s", 1, "\x1b[<0;5;5M")
		c.pump()
		if s := c.take(crp.TOUT, 1); !strings.Contains(s, "[redraw]") {
			t.Errorf("no image of the clicked pane: %q", s)
		}
	})
}

// At most a size in 100 ms and a forced image in 250 ms; the last one is never lost.
func TestSizeRates(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		time.Sleep(time.Second)
		b.f.set(func() { b.f.calls = nil })
		for i := range int64(50) {
			c.size("s", 1, 81+i, 24, false)
			time.Sleep(10 * time.Millisecond)
			c.pump()
		}
		time.Sleep(time.Second)
		if n := b.f.count("size"); n > 6 || n < 5 || b.f.last().cols != 130 || b.f.count("winch") != 0 {
			t.Error(n, "sizes, last", b.f.last().cols, b.f.count("winch"))
		}
		for range 50 {
			c.size("s", 1, 130, 24, false)
			time.Sleep(10 * time.Millisecond)
			c.pump()
		}
		time.Sleep(time.Second)
		c.pump()
		if n := b.f.count("winch"); n > 4 || n < 2 {
			t.Error(n, "images")
		}
	})
}

// Sums only: neither the statistics nor the log say what was typed or shown, or when.
func TestStatsAndLog(t *testing.T) {
	inBed(t, func(b *bed) {
		c := b.conn("A")
		c.sub("s", 1)
		c.in("k", "s", 1, "tajne", 0)
		c.in("k", "s", 1, "\xff", 0)
		c.in("k", "s", 1, "tajne", 0)
		got := map[string]string{}
		b.h.Stats(func(k, v string) { got[k] = v })
		want := map[string]string{"term": "1", "term_opened": "1", "term_drops": "0", "term_backups": "0", "term_halts": "1", "term_applied": "1",
			"term_refused": "2", "term_refused_kinds": "k:2,p:0,m:0,r:0", "term_unknown": "0", "term_codes": "E_IN_UTF8:1,E_TERM_HALT:1"}
		if fmt.Sprint(got) != fmt.Sprint(want) {
			t.Error(got)
		}
		b.mu.Lock()
		defer b.mu.Unlock()
		if len(b.log) != 0 {
			t.Error(b.log)
		}
	})
}
