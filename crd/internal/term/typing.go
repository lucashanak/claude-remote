package term

import (
	"errors"
	"time"
	"unicode/utf8"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// item is one waiting TIN of kind k, p or m.
type item struct {
	in    *daemon.TermIn
	code  string // found when it came; told in its turn
	ctrlC bool
	shut  bool // it came to a closed lock or a stopped input: it will be refused
	size  int
	at    time.Time
}

// take queues an input; it runs on the connection's reader.
func (a *attach) take(in *daemon.TermIn) {
	defer a.caught()
	p, stop, _ := a.g.Trace()
	it := &item{in: in, ctrlC: in.K == "k" && string(in.Blob) == "\x03", shut: p != 0 || stop != "no", size: len(in.Blob), at: time.Now()}
	a.mu.Lock()
	defer a.mu.Unlock()
	if in.K == "r" {
		if len(a.replies) >= 32 {
			in.Blob = nil // no reply at all: refused in run
		}
		a.replies = append(a.replies, in)
		wake(a.kick)
		return
	}
	paste := in.K == "p"
	switch {
	case it.ctrlC: // one byte, and the contract bounds their number
	case it.shut:
		it.drop(shape(in, crp.ETermLocked))
	case paste && a.pasteBytes+it.size > maxPaste:
		it.drop(crp.EInSize)
	case !paste && a.keyBytes+it.size > maxKeys, a.over, !a.h.mem.take(it.size):
		it.drop(crp.EBusy)
	default:
		a.held += it.size
		if paste {
			a.pasteBytes += it.size
		} else {
			a.keyBytes += it.size
		}
	}
	a.in = append(a.in, it)
	wake(a.typed)
}

// drop lets go of the bytes now; the refusal is told in its turn.
func (it *item) drop(code string) { it.code, it.size, it.in.Blob = code, 0, nil }

// shape is what is wrong with the bytes of in whatever tmux says, else code.
func shape(in *daemon.TermIn, code string) string {
	switch in.K {
	case "k":
		if _, c := parseKeys(in.Blob); c != "" {
			return c
		}
	case "m":
		if _, ok := parseMouse(in.Blob, nil); !ok {
			return crp.EInUnsupport
		}
	}
	return code
}

// pop takes the first n inputs out.
func (a *attach) pop(n int) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.over {
		return
	}
	for _, it := range a.in[:n] {
		if it.ctrlC {
			continue
		}
		a.held -= it.size
		a.h.mem.give(it.size)
		if it.in.K == "p" {
			a.pasteBytes -= it.size
		} else {
			a.keyBytes -= it.size
		}
	}
	a.in = append([]*item(nil), a.in[n:]...)
}

func (a *attach) queued() []*item {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.in[:len(a.in):len(a.in)]
}

// begin and settle are TermGen's, with the count of what runs (Stop waits for it) and of the results.
func (a *attach) begin(found string, in ...*daemon.TermIn) string {
	a.h.mu.Lock()
	a.h.writing++
	a.h.mu.Unlock()
	code := a.g.Begin(found, in...)
	if code != "" {
		a.finished(crp.InRefused, code, in[0].K, len(in), 1)
	}
	return code
}

func (a *attach) settle(st, code string, in ...*daemon.TermIn) {
	a.g.Done(st, code, in...)
	a.finished(st, code, in[0].K, len(in), 1)
}

func (a *attach) finished(st, code, kind string, n, starts int) {
	a.h.mu.Lock()
	a.h.writing -= starts
	a.h.counts[st] += int64(n)
	if st == crp.InRefused {
		a.h.refused[kind] += int64(n)
	}
	if code != "" {
		a.h.counts[code] += int64(n)
	}
	if st != crp.InApplied && code != crp.ETermHalt && code != crp.ETermGen && (kind == "k" || kind == "p") {
		a.h.counts["halts"]++
	}
	a.h.idle.Broadcast()
	a.h.mu.Unlock()
	wake(a.kick) // a renew that waited for this result may be due
}

// typist is the state of type_.
type typist struct {
	*attach
	release func()    // the session is ours
	escAt   time.Time // the last Escape
	begun   []*daemon.TermIn
	starts  int // calls of begin for them
}

// type_ writes the input in the order of n.
func (a *attach) type_() {
	t := &typist{attach: a}
	defer func() {
		if len(t.begun) > 0 { // a panic: nobody else would answer them
			t.finish(crp.InUnknown, crp.EInPartial)
		}
		time.Sleep(time.Until(t.escAt.Add(escHold)))
		t.free()
	}()
	defer a.caught()
	for !a.stopped() {
		wait := time.Hour
		if t.release != nil {
			if wait = time.Until(t.escAt.Add(escHold)); wait <= 0 {
				t.free()
				continue
			}
		}
		if q := a.queued(); len(q) > 0 {
			a.seam("writer")
			var again time.Duration
			switch q[0].in.K {
			case "p":
				again = t.paste(q)
			case "m":
				t.mouseEvents(q[0])
			default:
				t.keys(q)
			}
			if again == 0 {
				continue
			}
			wait = min(wait, again)
		}
		timer := time.NewTimer(wait)
		select {
		case <-a.quit:
		case <-a.typed:
		case <-timer.C:
		}
		timer.Stop()
	}
}

// free gives the session back, but not while a key behind an Escape would be read as Alt: then type_ does it later.
func (t *typist) free() {
	if t.release != nil && time.Since(t.escAt) >= escHold {
		t.release()
		t.release = nil
	}
}

func (t *typist) start(found string, in ...*daemon.TermIn) string {
	code := t.begin(found, in...)
	if code == "" {
		t.begun, t.starts = append(t.begun, in...), t.starts+1
	}
	return code
}

func (t *typist) finish(st, code string) {
	in, n := t.begun, t.starts
	t.begun, t.starts = nil, 0
	t.g.Done(st, code, in...)
	t.finished(st, code, in[0].K, len(in), n)
}

// closed: the lock or the stop refuses it anyway; tmux is not asked, and copy-mode is left alone.
func (t *typist) closed(it *item) bool {
	p, stop, live := t.g.Trace()
	return !live || !it.ctrlC && (it.shut || p != 0 || stop != "no")
}

// turn waits for the session; esc = an Escape comes first, it may follow another one at once.
func (t *typist) turn(exp time.Time, esc bool) string {
	if t.release != nil {
		if esc {
			return ""
		}
		time.Sleep(time.Until(t.escAt.Add(escHold)))
		t.free()
	}
	release, ok := t.h.turns.Acquire(t.ses.Key, time.Until(exp))
	if !ok {
		return crp.EBusy
	}
	t.release = release
	if time.Now().After(exp) {
		return crp.EInExpired
	}
	return ""
}

// yield gives the session back behind a batch.
func (t *typist) yield(esc bool) {
	if esc {
		t.escAt = time.Now()
	}
	t.free()
}

// check asks tmux right before a write: the code of the refusal, or ok. It writes nothing. mouse: copy-mode is no reason.
func (t *typist) check(exp time.Time, mouse bool) (c tmuxgate.TermClient, code string) {
	for {
		t.mu.Lock()
		cl, pane := t.cl, t.ses.Pane
		t.mu.Unlock()
		if t.stopped() {
			return c, crp.ETermGen
		}
		if cl == nil {
			return c, crp.ETermLocked // it is being replaced for a new image
		}
		if _, err := t.h.tm.Guard(); err != nil {
			t.end("refused", crp.ETmuxSocket)
			return c, crp.ETmuxSocket
		}
		look, err := t.h.tm.TermLook()
		if errors.Is(err, tmuxgate.ErrTimeout) {
			if time.Now().After(exp) {
				return c, crp.EInExpired
			}
			continue // a server that stands still proves nothing
		}
		if t.client() != cl {
			return c, crp.ETermLocked
		}
		c, ok := mine(look, cl)
		switch {
		case err != nil || !ok || !t.bound(c):
			t.end(t.why())
			return c, crp.ETermGen
		case c.Passthrough != "off":
			t.end("refused", crp.ETermTmux)
			return c, crp.ETermGen
		}
		t.mu.Lock()
		t.mouse, t.mouseAt = look.Mouse, time.Now()
		if c.Pane != pane {
			t.want = c.Pane
		}
		t.mu.Unlock()
		if c.Pane != pane {
			wake(t.kick)
		}
		switch {
		case time.Now().After(exp):
			return c, crp.EInExpired
		case c.Pane != pane:
			return c, crp.ETermPane
		case c.Dead || c.Off || c.Sync:
			return c, crp.ETermPane
		case c.Mode == "" || mouse && copyMode(c.Mode):
			return c, ""
		case copyMode(c.Mode):
			_ = t.h.tm.CancelMode(pane)
			return c, crp.ETermScroll
		}
		return c, crp.EPaneMode
	}
}

func copyMode(m string) bool { return m == "copy-mode" || m == "view-mode" }

// own takes the window for this device: it types.
func (t *typist) own(c tmuxgate.TermClient) {
	t.mu.Lock()
	cl, ignore, quiet := t.cl, t.ignore, t.quiet
	t.mu.Unlock()
	if cl == nil {
		return
	}
	if ignore && t.h.tm.IgnoreSize(c.TTY, false) == nil {
		t.mu.Lock()
		t.ignore = false
		t.mu.Unlock()
	}
	if ignore || !owns(c) {
		_ = cl.Winch()
	}
	if quiet {
		t.writeMarker(cl.TTY())
		t.mu.Lock()
		t.quiet = false
		t.mu.Unlock()
	}
}

// A redraw may take what the user saw off the screen for a moment: so often, and so long apart, is it looked for.
const (
	seeTries = 3
	seeGap   = 40 * time.Millisecond
)

// write runs one batch whose inputs have begun; false = they are answered. more = a batch of them is in the pane already.
func (t *typist) write(w tmuxgate.TermWrite, more bool, exp time.Time) bool {
	wrote, err := t.tryWrite(w)
	for i := 1; i < seeTries && errors.Is(err, tmuxgate.ErrNotSeen); i++ {
		time.Sleep(seeGap)
		_, code := t.check(exp, false)
		if code == "" && t.g.Redrawn(t.begun[0]) {
			code = crp.ETermLocked
		}
		if code != "" {
			if more {
				t.finish(crp.InUnknown, crp.EInPartial)
			} else {
				t.finish(crp.InRefused, code)
			}
			return false
		}
		wrote, err = t.tryWrite(w)
	}
	switch {
	case errors.Is(err, tmuxgate.ErrTimeout):
		t.finish(crp.InUnknown, crp.ETimeout)
	case errors.Is(err, tmuxgate.ErrNotSeen) && !more:
		t.finish(crp.InRefused, crp.ETermSeen)
	case err != nil || !wrote && more:
		t.finish(crp.InUnknown, crp.EInPartial)
	case !wrote:
		t.finish(crp.InRefused, crp.ETermPane)
	default:
		return true
	}
	return false
}

func (t *typist) tryWrite(w tmuxgate.TermWrite) (wrote bool, err error) {
	if len(w.Text) > 0 {
		w.Buf = t.h.bufs.New()
	}
	wrote, err = t.h.tm.TermWrite(w)
	if w.Buf != "" {
		if err != nil && !errors.Is(err, tmuxgate.ErrNotSeen) && errors.Is(t.h.tm.DeleteBuffer(w.Buf), tmuxgate.ErrTimeout) {
			t.h.bufs.Lost(w.Buf)
		} else {
			t.h.bufs.Drop(w.Buf)
		}
	}
	return wrote, err
}

func (t *typist) keys(q []*item) {
	it := q[0]
	code := it.code
	var ops []op
	switch {
	case time.Now().After(it.in.Exp):
		code = crp.EInExpired
	case code == "":
		ops, code = parseKeys(it.in.Blob)
	}
	if t.closed(it) {
		if t.start(code, it.in) == "" {
			t.finish(crp.InRefused, crp.ETermLocked)
		}
		t.pop(1)
		return
	}
	if code == "" {
		code = t.turn(it.in.Exp, ops[0].key == escape)
	}
	var c tmuxgate.TermClient
	if code == "" {
		c, code = t.check(it.in.Exp, false)
	}
	n := 1
	if t.start(code, it.in) != "" {
		t.pop(1)
		t.free()
		return
	}
	w := tmuxgate.TermWrite{Pane: c.Pane, See: it.in.See, Saw: it.in.Saw, Sum: it.in.Sum}
	rest, full := batch(&w, ops)
	alone := it.ctrlC && t.closed(&item{})
	for i, next := range t.queued() { // what came meanwhile goes along, whole inputs only; nothing is left when the attach closed
		if i == 0 {
			continue
		}
		// an answer goes alone: the next one may be for the dialog this one ends, so the screen is looked at before each
		if full || alone || it.in.Saw != "" || next.in.K != "k" || next.in.See != it.in.See || next.code != "" || t.closed(next) || time.Now().After(next.in.Exp) {
			break
		}
		more, code := parseKeys(next.in.Blob)
		if code != "" {
			break
		}
		text, keys := len(w.Text), len(w.Keys)
		left, f := batch(&w, more)
		if len(left) > 0 || t.start("", next.in) != "" {
			w.Text, w.Keys = w.Text[:text], w.Keys[:keys]
			if len(left) == 0 {
				n++ // refused: answered
			}
			break
		}
		n++
		full = f
	}
	t.own(c)
	for more := false; ; more = true {
		if !t.write(w, more, it.in.Exp) {
			t.pop(n)
			t.free()
			return
		}
		esc := len(w.Keys) > 0 && w.Keys[len(w.Keys)-1] == escape
		if len(rest) == 0 {
			t.finish(crp.InApplied, "")
			t.pop(n)
			t.yield(esc)
			return
		}
		// one input of several batches: each is checked like the first
		t.yield(esc)
		code := t.turn(it.in.Exp, rest[0].key == escape)
		if code == "" {
			_, code = t.check(it.in.Exp, false)
		}
		if p, stop, live := t.g.Trace(); code != "" || p != 0 || stop != "no" || !live || t.g.Redrawn(it.in) {
			t.finish(crp.InUnknown, crp.EInPartial)
			t.pop(n)
			t.free()
			return
		}
		w = tmuxgate.TermWrite{Pane: w.Pane, See: w.See, Saw: w.Saw, Sum: w.Sum}
		rest, _ = batch(&w, rest)
	}
}

// paste writes the pieces of one paste together; >0 = wait so long for the next one.
func (t *typist) paste(q []*item) time.Duration {
	n, whole, code, size := 0, false, "", 0
	for _, it := range q {
		if it.in.K != "p" || n > 0 && !it.in.Cont {
			break
		}
		n++
		size += it.size
		if code == "" {
			code = it.code
		}
		if whole = !it.in.More; whole {
			break
		}
	}
	q = q[:n]
	in := make([]*daemon.TermIn, n)
	for i, it := range q {
		in[i] = it.in
	}
	now := time.Now()
	last := q[n-1]
	refuse := func(code string) time.Duration {
		if t.start(code, in...) == "" {
			t.finish(crp.InRefused, crp.ETermHalt)
		}
		t.pop(n)
		t.free()
		return 0
	}
	if now.After(last.in.Exp) {
		code = crp.EInExpired
	}
	switch {
	case t.closed(q[0]), code != "":
		return refuse(code)
	case !whole:
		if d := min(pasteGap-now.Sub(last.at), pasteMax-now.Sub(q[0].at)); d > 0 {
			return d
		}
		return refuse(crp.EInExpired)
	}
	text := make([]byte, 0, size)
	for _, x := range in {
		text = append(text, x.Blob...)
	}
	text = cleanPaste(text)
	if !utf8.Valid(text) {
		return refuse(crp.EInUTF8)
	}
	if code := t.turn(last.in.Exp, false); code != "" {
		return refuse(code)
	}
	c, code := t.check(last.in.Exp, false)
	if code != "" {
		return refuse(code)
	}
	if t.start("", in...) != "" {
		t.pop(n)
		t.free()
		return 0
	}
	t.own(c)
	if len(text) == 0 || t.write(tmuxgate.TermWrite{Pane: c.Pane, Text: text, Paste: true, See: in[0].See, Saw: in[0].Saw, Sum: in[0].Sum}, false, last.in.Exp) {
		t.finish(crp.InApplied, "")
	}
	t.pop(n)
	t.free()
	return 0
}

// mouseEvents go into the PTY: tmux has to find the pane under the pointer.
func (t *typist) mouseEvents(it *item) {
	defer t.pop(1)
	code := it.code
	if time.Now().After(it.in.Exp) {
		code = crp.EInExpired
	} else if code == "" {
		code = shape(it.in, "")
	}
	if t.closed(it) {
		if t.start(code, it.in) == "" {
			t.finish(crp.InRefused, crp.ETermLocked)
		}
		return
	}
	var c tmuxgate.TermClient
	if code == "" {
		c, code = t.check(it.in.Exp, true)
	}
	click, ok := parseMouse(it.in.Blob, &c)
	t.mu.Lock()
	foreign := t.mouse != mouse35a // of a binding somebody made: a click could run anything
	cl := t.cl
	t.mu.Unlock()
	if (code == "" || code == crp.ETermPane || code == crp.EPaneMode) && (!ok || foreign) {
		code = crp.EInUnsupport
	}
	if t.start(code, it.in) != "" {
		return
	}
	if cl == nil || code != "" {
		t.finish(crp.InRefused, crp.ETermLocked)
		return
	}
	if _, err := cl.Write(tmuxMouse(it.in.Blob)); err != nil {
		t.finish(crp.InUnknown, crp.EInPartial)
		return
	}
	cl.Drained(mouseRead)
	t.finish(crp.InApplied, "")
	if click {
		t.check(it.in.Exp, true) // the click may have made another pane the active one
	}
}
