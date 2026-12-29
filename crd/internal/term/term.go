// Package term serves the feature term.pty (batch B7): a tab's terminal is a tmux client on a PTY of the daemon. The
// output goes out in TOUT; keys go into the pane by one short tmux process a batch, never through the PTY, where tmux
// would take them for its own (C-b). What may be written when is decided by daemon.TermGen, not here.
//
// The content of keys and output is never logged, never in an argv and never in an error.
package term

import (
	"fmt"
	"io"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	_ "embed"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/lane"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// Limits (12 §2.10).
const (
	maxConn     = 8  // attaches of one connection
	maxHost     = 16 // and of all
	maxStarts   = 10 // a second and connection; further ones wait
	minFreePTY  = 64
	maxKeys     = 64 << 10 // waiting input of one attach, pastes apart
	maxPaste    = 1 << 20
	pasteGap    = 2 * time.Second
	pasteMax    = 30 * time.Second
	escHold     = 300 * time.Millisecond // a key right behind an Escape is read as Alt and that key
	mouseRead   = 50 * time.Millisecond
	watchEvery  = time.Second
	stopWait    = 3 * time.Second
	closeWait   = 500 * time.Millisecond
	faultWindow = 10 * time.Minute
)

// tmuxVersions are the servers this was measured on. A newer one may rewrite control characters in a paste.
var tmuxVersions = []string{"3.5a"}

// mouse35a are the mouse bindings tmux 3.5a starts with.
//
//go:embed testdata/mouse-3.5a.txt
var mouse35a string

// Tmux is what the terminal needs of the gate (a test puts its own here).
type Tmux interface {
	lane.Tmux
	TermSession(sid string) (tmuxgate.TermSession, bool, error)
	TermAlive(key tmuxgate.SessionKey) (session, server bool, err error)
	TermLook() (tmuxgate.TermLook, error)
	TermWrite(w tmuxgate.TermWrite) (bool, error)
	CancelMode(pane string) error
	IgnoreSize(tty string, on bool) error
	DetachClient(tty string) error
	Open(id string, cols, rows int, ignoreSize bool) (Client, error) // id is $N: the name may have gone to another session
	FreePTYs() int
}

// Client is a running tmux client. Closing it makes Read fail and ends the process.
type Client interface {
	io.ReadWriteCloser
	TTY() string
	Pid() int64
	SetSize(cols, rows int) error
	Winch() error
	Drained(d time.Duration)
	Wait()
}

type gate struct{ *tmuxgate.Gate }

func (g gate) Guard() (string, error) { return tmuxgate.Guard(g.Sock) }
func (g gate) FreePTYs() int          { return daemon.FreePTYs() }
func (g gate) Open(id string, cols, rows int, ignoreSize bool) (Client, error) {
	return openClient(g.Gate, id, cols, rows, ignoreSize)
}

func init() {
	daemon.RegisterTerm(func(env *daemon.TermEnv) (daemon.TermHandler, error) {
		h := New(gate{&tmuxgate.Gate{Sock: env.Paths.TmuxSock, Allowed: env.Paths.UnderRoot}}, env.Paths,
			func(ev string, kv ...any) { env.Log.Log(ev, kv...) })
		h.turns, h.bufs = lane.Shared, lane.Bufs
		if env.Paths.Test {
			h.panicAt = os.Getenv("CRD_TEST_TERM_PANIC")
		}
		go h.watch(nil)
		return h, nil
	})
}

// Handler has the attaches of all connections (daemon.TermHandler).
type Handler struct {
	tm    Tmux
	paths daemon.Paths
	log   func(ev string, kv ...any)
	turns *lane.Lanes
	bufs  *lane.Buffers
	mem   *budget

	panicAt string // test mode only: "<reader|parser|writer|watcher>:<sid>" panics there

	mu      sync.Mutex
	idle    *sync.Cond // writing or open went down
	all     map[*daemon.TermGen]*attach
	last    map[[2]string]*attach // by connection and sid: a new client waits for the end of the old one
	open    int                   // attaches whose client is not closed yet
	starts  map[string][]time.Time
	stopped string
	writing int
	faults  map[tmuxgate.SessionKey]time.Time // zero time = quarantine
	counts  map[string]int64
	refused map[string]int64 // by the kind of the input: a pointer that moves must not hide a lost key
	beat    time.Time

	closing sync.Mutex // clients are closed one by one: many at once is what tmux crashed on
}

// New makes a handler on tm.
func New(tm Tmux, paths daemon.Paths, log func(ev string, kv ...any)) *Handler {
	h := &Handler{tm: tm, paths: paths, log: log, turns: &lane.Lanes{}, bufs: &lane.Buffers{}, mem: &budget{max: daemon.TermBudget},
		all: map[*daemon.TermGen]*attach{}, last: map[[2]string]*attach{}, starts: map[string][]time.Time{},
		faults: map[tmuxgate.SessionKey]time.Time{}, counts: map[string]int64{}, refused: map[string]int64{}, beat: time.Now()}
	h.idle = sync.NewCond(&h.mu)
	return h
}

func (h *Handler) find(g *daemon.TermGen) *attach {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.all[g]
}

func (h *Handler) count(k string) {
	h.mu.Lock()
	h.counts[k]++
	h.mu.Unlock()
}

// Sub implements daemon.TermHandler, like the methods below.
func (h *Handler) Sub(g *daemon.TermGen) {
	h.mu.Lock()
	n, live := 0, 0 // one that is only closing holds no place: a tab may be opened again and again
	for o, a := range h.all {
		if a.stopped() {
			continue
		}
		live++
		if o.Conn == g.Conn {
			n++
		}
	}
	code := h.stopped
	if code == "" && (n >= maxConn || live >= maxHost || h.open >= 2*maxHost) {
		code = crp.EBusy
	}
	if code != "" {
		h.mu.Unlock()
		g.End("refused", code)
		return
	}
	slot := [2]string{g.Conn, g.Sid}
	a := newAttach(h, g, h.last[slot])
	h.all[g], h.last[slot] = a, a
	h.open++
	h.mu.Unlock()
	go a.run()
	go a.type_()
}

// Unsub ends the attach of g.
func (h *Handler) Unsub(g *daemon.TermGen) {
	if a := h.find(g); a != nil {
		a.stop()
	}
}

// Gone ends those of a closed connection.
func (h *Handler) Gone(conn string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.starts, conn)
	for g, a := range h.all {
		if g.Conn == conn {
			a.stop()
		}
	}
}

// Ack moves the window.
func (h *Handler) Ack(g *daemon.TermGen, o int64) {
	if a := h.find(g); a != nil {
		a.mu.Lock()
		a.acked = max(a.acked, o)
		a.mu.Unlock()
		wake(a.kick)
	}
}

// Size wakes the attach.
func (h *Handler) Size(g *daemon.TermGen) {
	if a := h.find(g); a != nil {
		wake(a.kick)
	}
}

// In queues one input.
func (h *Handler) In(g *daemon.TermGen, in *daemon.TermIn) {
	a := h.find(g)
	if a == nil {
		g.Begin(crp.ETermGen, in)
		return
	}
	a.take(in)
}

// Refuse implements daemon.TermHandler.
func (h *Handler) Refuse(code string) {
	h.mu.Lock()
	h.stopped = code
	var gens []*attach
	for _, a := range h.all {
		gens = append(gens, a)
	}
	h.mu.Unlock()
	for _, a := range gens {
		a.end("refused", code)
	}
}

// Stop implements daemon.TermHandler.
func (h *Handler) Stop(code string) {
	h.Refuse(code)
	late := false
	t := time.AfterFunc(stopWait, func() {
		h.mu.Lock()
		late = true
		h.idle.Broadcast()
		h.mu.Unlock()
	})
	defer t.Stop()
	h.mu.Lock()
	defer h.mu.Unlock()
	for (h.writing > 0 || h.open > 0) && !late {
		h.idle.Wait()
	}
}

// Resume implements daemon.TermHandler.
func (h *Handler) Resume() {
	h.mu.Lock()
	h.stopped = ""
	h.mu.Unlock()
}

// Stats adds sums only: nothing here grows with a key.
func (h *Handler) Stats(add func(k, v string)) {
	h.mu.Lock()
	defer h.mu.Unlock()
	add("term", strconv.Itoa(len(h.all)))
	var codes []string
	for _, k := range []string{"opened", "drops", "backups", "halts", "applied", "refused", "unknown"} {
		add("term_"+k, strconv.FormatInt(h.counts[k], 10))
	}
	for k, n := range h.counts {
		if strings.HasPrefix(k, "E_") {
			codes = append(codes, k+":"+strconv.FormatInt(n, 10))
		}
	}
	slices.Sort(codes)
	add("term_codes", strings.Join(append(codes, "-")[:max(len(codes), 1)], ","))
	add("term_refused_kinds", fmt.Sprintf("k:%d,p:%d,m:%d,r:%d", h.refused["k"], h.refused["p"], h.refused["m"], h.refused["r"]))
}

// Heartbeat is the last turn of the watch.
func (h *Handler) Heartbeat() time.Time {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.beat
}

// allowed says when conn may start another client.
func (h *Handler) allowed(conn string) time.Duration {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := time.Now()
	s := slices.DeleteFunc(h.starts[conn], func(t time.Time) bool { return now.Sub(t) >= time.Second })
	if len(s) >= maxStarts {
		h.starts[conn] = s
		return s[0].Add(time.Second).Sub(now)
	}
	h.starts[conn] = append(s, now)
	return 0
}

// fault notes a panic; the second one in a session within 10 minutes shuts it out until the daemon starts again.
func (h *Handler) fault(key tmuxgate.SessionKey, site string) {
	h.mu.Lock()
	at, before := h.faults[key]
	if now := time.Now(); before && (at.IsZero() || now.Sub(at) < faultWindow) {
		h.faults[key] = time.Time{}
	} else {
		h.faults[key] = now
	}
	h.mu.Unlock()
	h.log("CRITICAL", "term-panic", site)
}

func (h *Handler) quarantined(key tmuxgate.SessionKey) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	at, ok := h.faults[key]
	return ok && at.IsZero()
}

// foreign: tty is a live client of ours that belongs to another device or session.
func (h *Handler) foreign(tty, marker string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	for g, a := range h.all {
		if c := a.client(); c != nil && c.TTY() == tty && g.Marker != marker {
			return true
		}
	}
	return false
}

// watch looks at the clients once a second, one question for all: never two at a time.
func (h *Handler) watch(stop <-chan struct{}) {
	t := time.NewTicker(watchEvery)
	defer t.Stop()
	for {
		h.look()
		select {
		case <-stop:
			return
		case <-t.C:
		}
	}
}

func (h *Handler) look() {
	defer func() {
		if r := recover(); r != nil {
			h.log("CRITICAL", "term-panic", daemon.PanicSite(r))
		}
	}()
	h.mu.Lock()
	h.beat = time.Now()
	var all []*attach
	for _, a := range h.all {
		all = append(all, a)
	}
	off := h.stopped != ""
	h.mu.Unlock()
	if !off {
		h.bufs.Clean(h.tm)
	}
	if len(all) == 0 {
		return
	}
	at := time.Now()
	look, err := h.tm.TermLook()
	if err != nil {
		return // silence is no proof of anything; the check before a write asks again
	}
	for _, a := range all {
		a.watched(look, at)
	}
}

func wake(c chan struct{}) {
	select {
	case c <- struct{}{}:
	default:
	}
}
