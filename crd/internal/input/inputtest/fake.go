// Package inputtest is the tmux, the claude, the clock and the connection the tests of package input run a plan on.
// Nothing outside tests imports it.
package inputtest

import (
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/input"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// Step is one write or one sleep, in the form of the golden vectors.
type Step struct {
	Tmux    []string
	Stdin   string
	SleepMs int64
}

// Fake is one pane with an idle claude. Every field may be changed under Lock or before the first IN.
type Fake struct {
	sync.Mutex
	Pane      string
	NoSession bool
	Moved     string // changed: the name belongs to another session now
	NotClaude bool
	Inode     string
	Box       string            // what the box holds
	Screen    *tmuxgate.Screen  // shown in place of the box
	Modes     []string          // the modes on the pane, the top one last
	Fail      map[string]error  // by call name: guard, pane, look, cancel, load, paste, enter, escape, delete, buffers
	On        func(name string) // before each call, with the lock held
	Swallow   bool              // Enter does not send
	Slow      time.Duration     // a paste is drawn this long after it
	Bufs      map[string]string
	Steps     []Step
	Calls     []string
	Sent      []string // the texts Enter sent
	Logged    []string
	now       time.Time
	drawAt    time.Time
	pendingBx string
}

// ErrTmux is a call that failed.
var ErrTmux = errors.New("tmux failed")

// Start is the clock of a new Fake.
var Start = time.UnixMilli(1_793_000_000_000)

// New is an idle claude in %7.
func New() *Fake {
	return &Fake{Pane: "%7", Inode: "1", Bufs: map[string]string{}, Fail: map[string]error{}, now: Start}
}

// Handler is a handler on f.
func (f *Fake) Handler() *input.Handler {
	return input.New(f, func(int64) bool { f.Lock(); defer f.Unlock(); return !f.NotClaude }, f.Now, f.Sleep,
		func(kv ...any) {
			f.Lock()
			defer f.Unlock()
			for _, v := range kv {
				if s, ok := v.(string); ok {
					f.Logged = append(f.Logged, s)
				}
			}
		})
}

// Now is the clock.
func (f *Fake) Now() time.Time { f.Lock(); defer f.Unlock(); return f.now }

// Set moves the clock to d after Start.
func (f *Fake) Set(d time.Duration) { f.Lock(); defer f.Unlock(); f.now = Start.Add(d) }

// Sleep moves the clock.
func (f *Fake) Sleep(d time.Duration) {
	f.Lock()
	defer f.Unlock()
	f.now = f.now.Add(d)
	f.Steps = append(f.Steps, Step{SleepMs: d.Milliseconds()})
}

func (f *Fake) call(name string) error {
	f.Calls = append(f.Calls, name)
	if f.On != nil {
		f.On(name)
	}
	return f.Fail[name]
}

// Guard and the rest implement input.Tmux.
func (f *Fake) Guard() (string, error) {
	f.Lock()
	defer f.Unlock()
	err := f.call("guard")
	return f.Inode, err
}

func (f *Fake) FirstPane(sid string) (tmuxgate.PaneRef, bool, error) {
	f.Lock()
	defer f.Unlock()
	err := f.call("pane")
	return tmuxgate.PaneRef{ID: f.Pane, Pid: 1, Session: tmuxgate.SessionKey{ID: "$" + sid + f.Moved}}, !f.NoSession, err
}

const rule = "────────────────────"

func (f *Fake) Look(string) (tmuxgate.Screen, error) {
	f.Lock()
	defer f.Unlock()
	if err := f.call("look"); err != nil {
		return tmuxgate.Screen{}, err
	}
	if f.pendingBx != "" && !f.now.Before(f.drawAt) {
		f.Box += f.pendingBx
		f.pendingBx = ""
	}
	if n := len(f.Modes); n > 0 {
		return tmuxgate.Screen{Modes: n, Mode: f.Modes[n-1]}, nil
	}
	if f.Screen != nil {
		return *f.Screen, nil
	}
	box := strings.Split(strings.ReplaceAll(f.Box, "\t", "    "), "\n")
	rows := "● done\n\n" + rule + "\n❯\u00a0" + strings.Join(box, "\n  ") + "\n" + rule + "\n  status\n"
	return tmuxgate.Screen{CurY: 3 + len(box) - 1, CurX: 2, Rows: rows}, nil
}

func (f *Fake) CancelMode(string) error {
	f.Lock()
	defer f.Unlock()
	err := f.call("cancel")
	if err == nil && len(f.Modes) > 0 {
		f.Modes = f.Modes[:len(f.Modes)-1]
	}
	return err
}

func (f *Fake) Load(buf string, text []byte) error {
	f.Lock()
	defer f.Unlock()
	f.Steps = append(f.Steps, Step{Tmux: tmuxgate.LoadArgs(buf), Stdin: string(text)})
	f.Bufs[buf] = string(text)
	return f.call("load")
}

func (f *Fake) Paste(buf, pane string) error {
	f.Lock()
	defer f.Unlock()
	f.Steps = append(f.Steps, Step{Tmux: tmuxgate.PasteArgs(buf, pane)})
	if err := f.call("paste"); err != nil {
		return err
	}
	f.pendingBx, f.drawAt = f.Bufs[buf], f.now.Add(f.Slow)
	delete(f.Bufs, buf)
	return nil
}

func (f *Fake) SendKey(pane string, k tmuxgate.Key) error {
	f.Lock()
	defer f.Unlock()
	f.Steps = append(f.Steps, Step{Tmux: tmuxgate.KeyArgs(pane, k)})
	if k == tmuxgate.KeyEscape {
		return f.call("escape")
	}
	if err := f.call("enter"); err != nil {
		return err
	}
	if !f.Swallow {
		f.Sent = append(f.Sent, f.Box)
		f.Box = ""
	}
	return nil
}

func (f *Fake) DeleteBuffer(buf string) error {
	f.Lock()
	defer f.Unlock()
	delete(f.Bufs, buf)
	return f.call("delete")
}

func (f *Fake) Buffers() ([]string, error) {
	f.Lock()
	defer f.Unlock()
	err := f.call("buffers")
	var out []string
	for b := range f.Bufs {
		if strings.HasPrefix(b, tmuxgate.BufPrefix) {
			out = append(out, b)
		}
	}
	return out, err
}

// Keys are the calls that wrote into the pane: paste, Enter, Escape.
func (f *Fake) Keys() []string {
	f.Lock()
	defer f.Unlock()
	var out []string
	for _, c := range f.Calls {
		if c == "paste" || c == "enter" || c == "escape" {
			out = append(out, c)
		}
	}
	return out
}

// Conn is a client connection.
type Conn struct {
	Name string
	Ch   chan crp.Frame
	Gone chan struct{} // nil: a connection of the socket
}

// NewConn is a connection named name.
func NewConn(name string) *Conn { return &Conn{Name: name, Ch: make(chan crp.Frame, 4096)} }

func (c *Conn) ID() string       { return c.Name }
func (c *Conn) Send(f crp.Frame) { c.Ch <- f }

// Revoked implements daemon.InputConn.
func (c *Conn) Revoked() <-chan struct{} { return c.Gone }

// Ack is the next INACK.
func (c *Conn) Ack(t testing.TB) crp.Frame {
	t.Helper()
	select {
	case f := <-c.Ch:
		return f
	case <-time.After(10 * time.Second):
		t.Fatal("no INACK in 10 s")
	}
	return crp.Frame{}
}

// Result is st, or st:code, of an INACK.
func Result(f crp.Frame) string {
	st, _ := crp.Str(f.Header, "st")
	if code, ok := crp.Str(f.Header, "code"); ok {
		return st + ":" + code
	}
	return st
}

// IN is an input frame.
func IN(sid string, iseq, exp int64, blob string) crp.Frame {
	return crp.NewFrame(crp.IN, crp.Obj{"sid": sid, "iseq": iseq, "exp": exp}, []byte(blob))
}
