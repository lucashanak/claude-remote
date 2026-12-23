package input

import (
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// Limits of the queues (R6). Waiting = accepted, its plan not started.
const (
	MaxWaitConn = 8
	MaxWaitHost = 32
	MaxRunning  = 8 // plans at once: a client that names many sids does not start as many tmux processes
	stopWait    = 3 * time.Second
	maxSid      = 1024 // bytes; tmux itself has no limit

	// The client sets exp this far ahead at most; one whose clock is wrong gets no more from here (H6, M10).
	maxTextExp = 10 * time.Second
	maxEscExp  = 4 * time.Second
)

func init() { daemon.RegisterInput(newHandler) }

func newHandler(env *daemon.InputEnv) (daemon.InputHandler, error) {
	sock := env.Paths.TmuxSock
	h := New(gate{&tmuxgate.Gate{Sock: sock, Allowed: env.Paths.UnderRoot}}, ClaudeInFront, time.Now, time.Sleep,
		func(kv ...any) { env.Log.Log("in", kv...) })
	return h, nil
}

// gate is the real Tmux: the gate and the socket guard on its path.
type gate struct{ *tmuxgate.Gate }

func (g gate) Guard() (string, error) { return tmuxgate.Guard(g.Sock) }

type job struct {
	c    daemon.InputConn
	sid  string
	iseq int64
	exp  int64
	blob []byte
	esc  bool
}

// lane is the queue of one sid; its worker runs while the lane is in Handler.lanes.
type lane struct{ jobs []*job }

type connState struct {
	last    int64 // the highest iseq seen, also of a refused IN
	waiting int
}

// Handler serves the IN frames of every connection (daemon.InputHandler).
type Handler struct {
	tm     Tmux
	claude func(panePid int64) bool
	now    func() time.Time
	sleep  func(time.Duration)
	log    func(kv ...any)
	slots  chan struct{}

	mu      sync.Mutex
	conns   map[daemon.InputConn]*connState
	lanes   map[string]*lane
	waiting int
	running int
	idle    *sync.Cond // running went down
	stopped string     // the refusal code while stopped, "" = serving
	quit    chan struct{}
	esc     map[string]time.Time // the last typed Escape of a sid
	bufs    map[string]bool      // buffers of running plans
	counts  map[string]int64     // results by st

	cleanMu sync.Mutex
	cleaned bool
}

// New builds a handler on tm; the clock and the /proc check are parameters for the tests.
func New(tm Tmux, claude func(int64) bool, now func() time.Time, sleep func(time.Duration), log func(kv ...any)) *Handler {
	h := &Handler{tm: tm, claude: claude, now: now, sleep: sleep, log: log, slots: make(chan struct{}, MaxRunning),
		conns: map[daemon.InputConn]*connState{}, lanes: map[string]*lane{}, quit: make(chan struct{}),
		esc: map[string]time.Time{}, bufs: map[string]bool{}, counts: map[string]int64{}}
	h.idle = sync.NewCond(&h.mu)
	return h
}

// Start runs once at the start of the daemon.
func (h *Handler) Start() {
	h.mu.Lock()
	off := h.stopped != ""
	h.mu.Unlock()
	if !off {
		h.cleanBuffers()
	}
}

// In takes one IN frame. It only checks and queues (the connection's reader must not wait for tmux, critique K13);
// the answer is one INACK, now or when the plan ended.
func (h *Handler) In(c daemon.InputConn, f crp.Frame) {
	sid, _ := crp.Str(f.Header, "sid")
	iseq, _ := crp.Int(f.Header, "iseq")
	exp, _ := crp.Int(f.Header, "exp")
	j := &job{c: c, sid: sid, iseq: iseq, blob: f.Blob, esc: isEscape(f.Blob)}
	most := maxTextExp
	if j.esc {
		most = maxEscExp
	}
	j.exp = min(exp, h.now().Add(most).UnixMilli())
	if r, now := h.accept(j); now {
		h.answer(j, r, 0)
	}
}

// accept queues j, or returns its answer.
func (h *Handler) accept(j *job) (result, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	cs := h.conns[j.c]
	if cs == nil {
		cs = &connState{}
		h.conns[j.c] = cs
	}
	if j.iseq <= cs.last {
		return result{st: crp.InDup}, true
	}
	cs.last = j.iseq
	if code := CheckBlob(j.blob); code != "" {
		return refused(code), true
	}
	if !validSid(j.sid) {
		return refused(crp.ENoSession), true
	}
	if h.stopped != "" {
		return refused(h.stopped), true
	}
	if cs.waiting >= MaxWaitConn || h.waiting >= MaxWaitHost {
		return refused(crp.EBusy), true
	}
	cs.waiting++
	h.waiting++
	l := h.lanes[j.sid]
	if l == nil {
		l = &lane{}
		h.lanes[j.sid] = l
		go h.work(j.sid, l)
	}
	l.jobs = append(l.jobs, j)
	return result{}, false
}

// validSid refuses what cannot be a session name: tmux keeps no ':' and no control character in one.
func validSid(sid string) bool {
	return sid != "" && len(sid) <= maxSid && !strings.ContainsFunc(sid, func(r rune) bool { return r == ':' || r < 0x20 || r == 0x7f })
}

// work runs the jobs of one sid one after another and ends with its lane.
func (h *Handler) work(sid string, l *lane) {
	for {
		h.slots <- struct{}{}
		h.mu.Lock()
		if len(l.jobs) == 0 {
			delete(h.lanes, sid)
			h.mu.Unlock()
			<-h.slots
			return
		}
		j := l.jobs[0]
		l.jobs = l.jobs[1:]
		h.unwait(j)
		h.running++
		p := &plan{h: h, j: j, start: h.now(), quit: h.quit}
		h.mu.Unlock()

		h.cleanBuffers()
		r := p.run()
		h.answer(j, r, h.now().Sub(p.start))

		h.mu.Lock()
		h.running--
		typedEsc := j.esc && h.esc[sid].After(p.start.Add(-1))
		h.idle.Broadcast()
		h.mu.Unlock()
		<-h.slots
		if typedEsc {
			h.sleep(escHold) // a key right behind an Escape is read as Alt+key: the first character would be lost
		}
	}
}

// unwait counts j out of the waiting ones (h.mu held).
func (h *Handler) unwait(j *job) {
	h.waiting--
	if cs := h.conns[j.c]; cs != nil {
		cs.waiting--
	}
}

func (h *Handler) answer(j *job, r result, took time.Duration) {
	hd := crp.Obj{"sid": j.sid, "iseq": j.iseq, "st": r.st}
	if r.st == crp.InApplied {
		hd["via"] = "keys"
	}
	if r.code != "" {
		hd["code"] = r.code
	}
	h.mu.Lock()
	h.counts[r.st]++
	h.mu.Unlock()
	// never the content: the session, the counter, the size, the result
	h.log("conn", j.c.ID(), "sid", daemon.TruncUTF8(j.sid, 256), "iseq", j.iseq, "len", len(j.blob), "st", r.st, "code", r.code, "ms", took.Milliseconds())
	j.c.Send(crp.NewFrame(crp.INACK, hd, nil))
}

// Gone: c ended. What it left waiting is dropped, a running plan goes on to its end.
func (h *Handler) Gone(c daemon.InputConn) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.drop(func(j *job) bool { return j.c == c })
	delete(h.conns, c)
}

// drop takes the waiting jobs that match out of every lane (h.mu held). The lane's worker ends by itself.
func (h *Handler) drop(match func(*job) bool) []*job {
	var out []*job
	for _, l := range h.lanes {
		var keep []*job
		for _, j := range l.jobs {
			if match(j) {
				h.unwait(j)
				out = append(out, j)
			} else {
				keep = append(keep, j)
			}
		}
		l.jobs = keep
	}
	return out
}

// Refuse refuses every new and every waiting IN with code from now on; the refusals are queued to the writers.
func (h *Handler) Refuse(code string) {
	h.mu.Lock()
	h.stopped = code
	out := h.drop(func(*job) bool { return true })
	h.mu.Unlock()
	for _, j := range out {
		h.answer(j, refused(code), 0)
	}
}

// Stop is Refuse and then the wait for the running plans, 3 s at the most; a plan still running then writes nothing
// more. Every INACK is queued to its writer when it returns, but for such a plan.
func (h *Handler) Stop(code string) {
	h.Refuse(code)
	h.mu.Lock()
	quit := h.quit
	h.mu.Unlock()
	t := time.AfterFunc(stopWait, func() {
		h.mu.Lock()
		if h.quit == quit {
			select {
			case <-quit:
			default:
				close(quit)
			}
		}
		h.idle.Broadcast()
		h.mu.Unlock()
	})
	defer t.Stop()
	h.mu.Lock()
	defer h.mu.Unlock()
	for h.running > 0 {
		select {
		case <-quit:
			return
		default:
		}
		h.idle.Wait()
	}
}

// Resume serves again (crd.off is gone).
func (h *Handler) Resume() {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.stopped = ""
	select {
	case <-h.quit:
		h.quit = make(chan struct{})
	default:
	}
}

// Idle reports that nothing waits, runs or holds a queue (tests).
func (h *Handler) Idle() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.lanes) == 0
}

func (h *Handler) stopCode() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.stopped == "" { // resumed meanwhile: this plan stays ended
		return crp.EOff
	}
	return h.stopped
}

// Stats adds the results since the start.
func (h *Handler) Stats(add func(k, v string)) {
	h.mu.Lock()
	defer h.mu.Unlock()
	add("in_applied", strconv.FormatInt(h.counts[crp.InApplied], 10))
	add("in_refused", strconv.FormatInt(h.counts[crp.InRefused], 10))
	add("in_unknown", strconv.FormatInt(h.counts[crp.InUnknown], 10))
}

// escapedLately: an Escape was typed into sid within the last second and no text since. The queue of a sid is one
// after another, so this and noteEscape never race for one sid.
func (h *Handler) escapedLately(sid string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	at, ok := h.esc[sid]
	return ok && h.now().Sub(at) < escMerge
}

func (h *Handler) noteEscape(sid string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.now()
	for s, at := range h.esc {
		if now.Sub(at) >= escMerge {
			delete(h.esc, s)
		}
	}
	h.esc[sid] = now
}

func (h *Handler) forgetEscape(sid string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.esc, sid)
}

func (h *Handler) newBuf() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	b := bufName()
	h.bufs[b] = true
	return b
}

func (h *Handler) dropBuf(b string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.bufs, b)
}

// cleanBuffers deletes the crp-in-* buffers a crashed daemon left in the tmux server, once: at the start, or before
// the first plan when tmux did not answer at the start.
func (h *Handler) cleanBuffers() {
	h.cleanMu.Lock()
	defer h.cleanMu.Unlock()
	if h.cleaned {
		return
	}
	if _, err := h.tm.Guard(); err != nil {
		return
	}
	bufs, err := h.tm.Buffers()
	if err != nil {
		return
	}
	h.cleaned = true
	for _, b := range bufs {
		h.mu.Lock()
		own := h.bufs[b]
		h.mu.Unlock()
		if !own {
			_ = h.tm.DeleteBuffer(b)
		}
	}
}
