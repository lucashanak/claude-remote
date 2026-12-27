package term

import (
	"errors"
	"sync"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// attach is one gen: run owns the client and the screen, a reader for each client empties its PTY, type_ (typing.go)
// writes the input. A panic in any of them, or in the watch, ends this attach only.
type attach struct {
	h     *Handler
	g     *daemon.TermGen
	prev  *attach
	kick  chan struct{} // run has something to do
	typed chan struct{} // type_ has
	data  chan chunk
	quit  chan struct{}
	done  chan struct{} // the client is closed
	once  sync.Once

	mu         sync.Mutex
	acked      int64
	ses        tmuxgate.TermSession // Pane: the active one the image is of
	cl         Client               // nil while it is being replaced, and at the end
	lost       bool                 // the client is not on its session any more
	paneAt     time.Time
	want       string // the active pane is this one now
	ignore     bool   // the client has no say in the size of the window
	quiet      bool   // and has not touched the marker
	mouse      string
	mouseAt    time.Time
	replies    []*daemon.TermIn
	in         []*item
	keyBytes   int
	pasteBytes int
	held       int // of the budget, by in
	over       bool

	// run only
	s         screen
	exited    chan struct{}
	force     bool // the pane changed: a new image
	resizedAt time.Time
	redrawnAt time.Time
	retryAt   time.Time
}

type chunk struct {
	cl  Client
	b   []byte
	eof bool
}

func newAttach(h *Handler, g *daemon.TermGen, prev *attach) *attach {
	return &attach{h: h, g: g, prev: prev, kick: make(chan struct{}, 1), typed: make(chan struct{}, 1), data: make(chan chunk, 2),
		quit: make(chan struct{}), done: make(chan struct{}), quiet: g.Quiet, ignore: g.Quiet,
		s: screen{mem: h.mem, cols: g.Cols, rows: g.Rows}}
}

func (a *attach) stop() { a.once.Do(func() { close(a.quit) }) }

func (a *attach) end(state, reason string) {
	a.g.End(state, reason)
	a.stop()
}

func (a *attach) stopped() bool {
	select {
	case <-a.quit:
		return true
	default:
		return false
	}
}

func (a *attach) client() Client {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.cl
}

// caught is deferred in every goroutine of the attach.
func (a *attach) caught() {
	if r := recover(); r != nil {
		a.h.fault(a.ses.Key, daemon.PanicSite(r))
		a.end("refused", crp.ETermFault)
	}
}

// seam is where a test makes a goroutine panic.
func (a *attach) seam(where string) {
	if a.h.panicAt != "" && a.h.panicAt == where+":"+a.g.Sid {
		panic("KANAREK-panika")
	}
}

func (a *attach) run() {
	defer a.close()
	defer a.caught()
	if code := a.start(); code != "" {
		a.end("refused", code)
		return
	}
	for {
		a.step()
		var timer <-chan time.Time
		if at := a.next(); !at.IsZero() {
			timer = time.After(max(time.Until(at), 0))
		}
		select {
		case <-a.quit:
			return
		case c := <-a.data:
			a.got(c)
		case <-a.kick:
		case <-timer:
		}
		// What was read before a time ran out counts. No more than what is here: a pane that writes without a pause would
		// fill the queue before anything of it is sent.
		for range len(a.data) {
			a.got(<-a.data)
		}
		if a.stopped() {
			return
		}
	}
}

// close ends the client and gives everything back.
func (a *attach) close() {
	a.stop()
	a.closeClient()
	a.s.free()
	a.mu.Lock()
	a.over = true
	a.h.mem.give(a.held)
	a.held, a.in = 0, nil
	a.mu.Unlock()
	h := a.h
	h.mu.Lock()
	delete(h.all, a.g)
	if k := [2]string{a.g.Conn, a.g.Sid}; h.last[k] == a {
		delete(h.last, k)
	}
	h.open--
	h.idle.Broadcast()
	h.mu.Unlock()
	a.prev = nil
	close(a.done)
}

func (a *attach) closeClient() {
	a.mu.Lock()
	cl := a.cl
	a.cl = nil
	a.mu.Unlock()
	if cl == nil {
		return
	}
	a.h.closing.Lock()
	defer a.h.closing.Unlock()
	_ = cl.Close()
	late := time.After(closeWait)
	for {
		select {
		case <-a.exited:
			return
		case <-a.data: // its reader must get to the end
		case <-late:
			return
		}
	}
}

// start binds the gen to a session and starts the client; the code of the refusal, "" = running.
func (a *attach) start() string {
	if a.prev != nil {
		select {
		case <-a.prev.done:
		case <-a.quit:
			return crp.ETermGen
		}
		a.prev = nil
	}
	for d := a.h.allowed(a.g.Conn); d > 0; d = a.h.allowed(a.g.Conn) {
		select {
		case <-time.After(d):
		case <-a.quit:
			return crp.ETermGen
		}
	}
	tm := a.h.tm
	if _, err := tm.Guard(); err != nil {
		return crp.ETmuxSocket
	}
	ses, ok, err := tm.TermSession(a.g.Sid)
	switch {
	case err != nil:
		return crp.ETmuxSocket
	case !ok:
		return crp.ENoSession
	}
	a.mu.Lock()
	a.ses, a.mouse, a.mouseAt = ses, ses.Mouse, time.Now()
	a.mu.Unlock()
	known := false
	for _, v := range tmuxVersions {
		known = known || v == ses.Version
	}
	switch {
	case !known || ses.DetachOnDestroy != "on" || ses.Passthrough != "off":
		return crp.ETermTmux
	case a.h.quarantined(ses.Key):
		return crp.ETermFault
	case tm.FreePTYs() < minFreePTY:
		return crp.EBusy
	}
	if !a.quiet {
		a.detachOld()
	}
	if a.stopped() {
		return crp.ETermGen
	}
	return a.open(true)
}

// open starts a client, the first one or one in place of a client that does not redraw.
func (a *attach) open(first bool) string {
	cl, err := a.h.tm.Open(a.ses.Key.ID, a.s.cols, a.s.rows, a.ignore)
	if errors.Is(err, errPTY) {
		return crp.EBusy
	} else if err != nil {
		return crp.ETmuxSocket
	}
	a.exited = make(chan struct{})
	a.mu.Lock()
	a.cl = cl
	quiet := a.quiet
	a.mu.Unlock()
	if first {
		a.g.Attached()
		a.h.count("opened")
	}
	a.s.attached(time.Now(), first)
	go a.reader(cl, a.exited)
	if !quiet {
		a.writeMarker(cl.TTY())
	}
	return ""
}

// reader empties the PTY in every state: a client that is slow must not hold up tmux.
func (a *attach) reader(cl Client, exited chan struct{}) {
	defer close(exited)
	defer a.caught()
	a.seam("reader")
	for {
		b := make([]byte, blockSize)
		n, err := cl.Read(b)
		if n > 0 {
			select {
			case a.data <- chunk{cl: cl, b: b[:n]}:
			case <-a.quit:
			}
		}
		if err != nil {
			break
		}
	}
	select {
	case a.data <- chunk{cl: cl, eof: true}:
	case <-a.quit:
	}
	cl.Wait()
}

func (a *attach) got(c chunk) {
	switch {
	case c.cl != a.client(): // of a client closed by us
	case c.eof:
		a.end(a.why())
	default:
		a.seam("parser")
		if err := a.s.read(c.b); err != nil {
			a.failed(err)
		}
	}
}

func (a *attach) failed(err error) {
	if errors.Is(err, errBudget) {
		a.end("refused", crp.EBusy)
	} else {
		a.end("refused", crp.ETermImage)
	}
}

// why the client is not on its session any more.
func (a *attach) why() (state, reason string) {
	for try := 0; ; try++ {
		session, server, err := a.h.tm.TermAlive(a.ses.Key)
		switch {
		case err != nil && try < 3:
			time.Sleep(100 * time.Millisecond)
			continue
		case err != nil:
			return "refused", crp.ETmuxSocket
		case !server:
			return "gone", "server-changed"
		case !session:
			return "gone", "ended"
		}
		return "detached", "external"
	}
}

// step does what is due.
func (a *attach) step() {
	a.mu.Lock()
	a.s.acked = a.acked
	replies := a.replies
	a.replies = nil
	if a.want != "" && a.want != a.ses.Pane {
		a.g.Rebind() // first: nothing may match the new pane with the ACK of the old one
		a.ses.Pane, a.paneAt, a.force = a.want, time.Now(), true
		a.s.repaned()
	}
	a.want = ""
	lost := a.lost
	a.mu.Unlock()
	if lost {
		a.end(a.why())
		return
	}
	for _, in := range replies {
		a.reply(in)
	}
	if again, err := a.s.overdue(time.Now()); err != nil {
		a.failed(err)
		return
	} else if again {
		a.again()
	}
	if a.s.drops > 0 {
		a.s.drops = 0
		a.h.count("drops")
	}
	a.output()
	now := time.Now()
	if a.s.ph == phLive && now.Sub(a.resizedAt) >= resizeGap && now.Sub(a.redrawnAt) >= redrawGap {
		t := a.g.Take()
		if t.Resize && !a.resize(t.Cols, t.Rows) {
			return
		}
		if t.Redraw || a.force {
			a.force = true
			if err := a.s.drain(); err != nil {
				a.failed(err)
				return
			}
			a.output()
		}
	}
	if a.s.drained() && !now.Before(a.retryAt) {
		// the last size first: an image of an older one opens nothing, and in a flood the next would be too late as well
		if at := a.resizedAt.Add(resizeGap); now.Before(at) {
			a.retryAt = at
			return
		}
		if t := a.g.Take(); t.Resize && !a.resize(t.Cols, t.Rows) {
			return
		}
		c, ok := a.keepWindow()
		if !ok {
			a.retryAt = time.Now().Add(redrawGap)
			return
		}
		if c.TTY != "" && (c.Cols != a.s.cols || c.Rows != a.s.rows) && time.Since(a.resizedAt) < seekMax {
			a.retryAt = time.Now().Add(sizeWait) // tmux could still draw for the size before
			return
		}
		if a.client().Winch() != nil {
			a.retryAt = time.Now().Add(redrawGap) // it has just ended; its reader tells
			return
		}
		a.redrawnAt, a.force = time.Now(), false
		a.s.winched(a.redrawnAt)
	}
}

// next is when step has to run again without an event; zero = never.
func (a *attach) next() (at time.Time) {
	sooner := func(t time.Time) {
		if !t.IsZero() && (at.IsZero() || t.Before(at)) {
			at = t
		}
	}
	sooner(a.s.limit)
	sooner(a.s.seekBy)
	now := time.Now()
	if a.s.drained() {
		sooner(a.retryAt)
	}
	if a.s.ph == phLive {
		for _, t := range []time.Time{a.resizedAt.Add(resizeGap), a.redrawnAt.Add(redrawGap)} {
			if t.After(now) {
				sooner(t)
			}
		}
	}
	return at
}

func (a *attach) output() {
	for {
		f := a.s.next(time.Now())
		if f == nil || !a.g.Out(f.blob, f.start, f.end) {
			return
		}
		if f.start && f.stale {
			a.g.Rebind() // the image is of the pane before: its ACK must open nothing
			a.force = true
		}
	}
}

func (a *attach) resize(cols, rows int) bool {
	if _, ok := a.keepWindow(); !ok {
		a.h.log("term-size", "conn", a.g.Conn, "why", "tmux does not answer")
	}
	cl := a.client()
	if cl.SetSize(cols, rows) != nil {
		a.end("refused", crp.ETermImage)
		return false
	}
	a.s.cols, a.s.rows, a.resizedAt = cols, rows, time.Now()
	return true
}

func owns(c tmuxgate.TermClient) bool { return c.WinCols == c.Cols && c.WinRows == c.Rows-c.StatusRows }

// keepWindow: a SIGWINCH makes this client the latest one, and the window would take its size. When the window has
// another size now, it is somebody else's and stays so. c is what tmux knows of the client (zero = it does not list it);
// false = tmux does not answer.
func (a *attach) keepWindow() (c tmuxgate.TermClient, answered bool) {
	look, err := a.h.tm.TermLook()
	if err != nil {
		return c, false
	}
	c, ok := mine(look, a.client())
	a.mu.Lock()
	ignore := a.ignore
	a.mu.Unlock()
	if !ok || ignore || owns(c) {
		return c, true
	}
	if a.h.tm.IgnoreSize(c.TTY, true) != nil {
		return c, false
	}
	a.mu.Lock()
	a.ignore = true
	a.mu.Unlock()
	return c, true
}

// again: tmux swallowed the SIGWINCH (it does when the client is behind). A new client draws anew.
func (a *attach) again() {
	a.h.count("backups")
	a.closeClient()
	if code := a.open(false); code != "" {
		a.end("refused", crp.ETermImage)
	}
}

// reply writes a reply of the emulator into the PTY, only one tmux asked for.
func (a *attach) reply(in *daemon.TermIn) {
	found := ""
	switch {
	case time.Now().After(in.Exp):
		found = crp.EInExpired
	case !a.s.answered(in.Blob, time.Now()):
		found = crp.EInUnsupport
	}
	if a.begin(found, in) != "" {
		return
	}
	if _, err := a.client().Write(in.Blob); err != nil {
		a.settle(crp.InUnknown, crp.EInPartial, in)
		return
	}
	a.settle(crp.InApplied, "", in)
}

// mine finds cl. The tty alone is not enough: tmux may still list an ended client whose number the new one got.
func mine(look tmuxgate.TermLook, cl Client) (tmuxgate.TermClient, bool) {
	for _, c := range look.Clients {
		if c.TTY == cl.TTY() && c.Pid == cl.Pid() {
			return c, true
		}
	}
	return tmuxgate.TermClient{}, false
}

// bound: the client is still on the session it was started for.
func (a *attach) bound(c tmuxgate.TermClient) bool {
	return c.Key == a.ses.Key && c.Created == a.ses.Created
}

// watched takes a look of the watch that began at at.
func (a *attach) watched(look tmuxgate.TermLook, at time.Time) {
	defer a.caught()
	a.mu.Lock()
	cl, pane, since := a.cl, a.ses.Pane, a.paneAt
	a.mu.Unlock()
	if cl == nil || a.stopped() {
		return
	}
	a.seam("watcher")
	c, ok := mine(look, cl)
	if !ok || a.client() != cl { // starting or ending; the reader knows an end
		return
	}
	if c.Passthrough != "off" && a.bound(c) {
		a.end("refused", crp.ETermTmux) // the pane could write an end of the image of its own
		return
	}
	a.mu.Lock()
	a.lost = !a.bound(c) // run asks why: this goroutine serves the others too
	a.mouse, a.mouseAt = look.Mouse, at
	if c.Pane != pane && at.After(since) {
		a.want = c.Pane
	}
	a.mu.Unlock()
	wake(a.kick)
}
