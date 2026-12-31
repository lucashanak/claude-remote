package input

import (
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// The delivery plan of one IN (R5). Times are those of the vectors 46 and 50.
const (
	settle     = 60 * time.Millisecond   // from the paste to the look before Enter
	settleMax  = 2 * time.Second         // a claude that has not drawn the paste yet gets this long
	goneMax    = 700 * time.Millisecond  // from Enter to the last look for the text
	looks      = 3                       // before a refusal: one look can fall into the middle of a redraw
	lookEvery  = 40 * time.Millisecond   // between two looks
	escHold    = 300 * time.Millisecond  // the queue of a sid after an Escape
	escMerge   = 1000 * time.Millisecond // a second Escape within this of the last typed one is not typed
	planBudget = 7500 * time.Millisecond // no step starts later: with one tmux call of 2 s the plan stays under 10 s
)

// Tmux is what the plan needs of the gate (a test puts its own here).
type Tmux interface {
	Guard() (inode string, err error)
	FirstPane(sid string) (tmuxgate.PaneRef, bool, error)
	Look(pane string) (tmuxgate.Screen, error)
	CancelMode(pane string) error
	Load(buf string, text []byte) error
	Paste(buf, pane string) error
	SendKey(pane string, k tmuxgate.Key) error
	DeleteBuffer(buf string) error
	Buffers() ([]string, error)
}

type result struct{ st, code string }

func refused(code string) result { return result{crp.InRefused, code} }
func unknown(code string) result { return result{crp.InUnknown, code} }

var applied = result{st: crp.InApplied}

// plan is one run. Until a write starts every end is `refused`: not one byte went into the pane. From then on it is
// `applied` or `unknown`, and after any failure no further key is sent (critique K7, H7): a tmux client that was
// killed may still have its command carried out later.
type plan struct {
	h     *Handler
	j     *job
	start time.Time
	quit  <-chan struct{} // closed when Stop will wait no longer
	inode string
	pane  string
	// release gives the session back; the worker calls it after the plan and its Escape hold.
	release func()
}

func (p *plan) over() bool {
	select {
	case <-p.quit:
		return true
	default:
		return p.h.now().Sub(p.start) >= planBudget
	}
}

// guard is the socket guard before a step: the same listener for the whole plan.
func (p *plan) guard() bool {
	ino, err := p.h.tm.Guard()
	if err != nil || (p.inode != "" && ino != p.inode) {
		return false
	}
	p.inode = ino
	return true
}

// writable is asked right before the first write.
func (p *plan) writable() (string, bool) {
	select {
	case <-p.quit:
		return p.h.stopCode(), false
	case <-p.j.c.Revoked():
		return crp.EInExpired, false
	default:
	}
	switch {
	case p.h.now().UnixMilli() > p.j.exp || p.over():
		return crp.EInExpired, false
	case !p.guard():
		return crp.ETmuxSocket, false
	}
	return "", true
}

func (p *plan) run() result {
	if p.h.now().UnixMilli() > p.j.exp {
		return refused(crp.EInExpired)
	}
	if p.j.esc && p.h.escapedLately(p.j.sid) {
		return applied
	}
	if !p.guard() {
		return refused(crp.ETmuxSocket)
	}
	ref, ok, err := p.h.tm.FirstPane(p.j.sid)
	if err != nil {
		return refused(crp.ETmuxSocket)
	}
	if !ok {
		return refused(crp.ENoSession)
	}
	if code := p.take(&ref); code != "" {
		return refused(code)
	}
	if !p.h.claude(ref.Pid) {
		return refused(crp.EPaneCmd)
	}
	p.pane = ref.ID
	code := ""
	for look := 1; look <= looks; look++ {
		if look > 1 {
			p.h.sleep(lookEvery)
		}
		scr, c := p.outOfMode()
		if c != "" {
			// a tmux that fails after a look that saw a dialog or a draft: that look is the answer. E_TMUX_SOCKET would
			// tell the client that nobody saw the screen, and the terminal's way would type Enter into the dialog
			if c == crp.ETmuxSocket && code != "" {
				c = code
			}
			return refused(c)
		}
		if p.j.esc {
			return p.escape()
		}
		if code = boxCode(readScreen(scr.Rows, scr.CurY)); code == "" {
			return p.text(ref.Pid)
		}
	}
	return refused(code)
}

// take waits for the turn in the session and looks again: the name may belong to another session by then.
func (p *plan) take(ref *tmuxgate.PaneRef) string {
	left := min(time.UnixMilli(p.j.exp).Sub(p.h.now()), planBudget-p.h.now().Sub(p.start))
	release, ok := p.h.turns.Acquire(ref.Session, left)
	if !ok {
		return crp.EBusy
	}
	p.release = release
	again, ok, err := p.h.tm.FirstPane(p.j.sid)
	switch {
	case err != nil:
		return crp.ETmuxSocket
	case !ok || again.Session != ref.Session:
		return crp.ENoSession
	}
	*ref = again
	return ""
}

// boxCode is why nothing may be typed on this screen, "" when the box is there, empty and gets the keys.
func boxCode(v view) string {
	switch {
	case v.dialog:
		return crp.EDialog
	case !v.box:
		return crp.ENoPrompt
	case !v.empty():
		return crp.EDraft
	}
	return ""
}

// outOfMode looks at the pane and ends copy-mode and view-mode (the app's own scrolling puts it there), which would
// swallow Enter. That writes nothing into the pane. Any other mode belongs to somebody at the terminal.
func (p *plan) outOfMode() (tmuxgate.Screen, string) {
	for try := 0; ; try++ {
		scr, err := p.h.tm.Look(p.pane)
		switch {
		case err != nil && try > 0: // the pane was in a mode at the last look
			return scr, crp.EPaneMode
		case err != nil:
			return scr, crp.ETmuxSocket
		case scr.Blocked:
			return scr, crp.ENoPrompt
		case scr.Modes == 0:
			return scr, ""
		case scr.Mode != "copy-mode" && scr.Mode != "view-mode", try == 3:
			return scr, crp.EPaneMode
		}
		_ = p.h.tm.CancelMode(p.pane) // rc 1 = the mode ended meanwhile; the next look decides
	}
}

func (p *plan) escape() result {
	if code, ok := p.writable(); !ok {
		return refused(code)
	}
	if p.h.tm.SendKey(p.pane, tmuxgate.KeyEscape) != nil {
		return unknown(crp.EInPartial)
	}
	p.h.noteEscape(p.j.sid)
	return applied
}

func (p *plan) text(panePid int64) result {
	body := p.j.blob[:len(p.j.blob)-1]
	buf := p.h.bufs.New()
	pasted := false
	defer func() {
		if !pasted { // -d of a paste that went through removed it
			_ = p.h.tm.DeleteBuffer(buf)
		}
		p.h.bufs.Drop(buf)
	}()
	if p.h.tm.Load(buf, body) != nil {
		return refused(crp.ETmuxSocket)
	}
	if code, ok := p.writable(); !ok {
		return refused(code)
	}
	p.h.forgetEscape(p.j.sid) // an Escape after this text is about another turn
	if p.h.tm.Paste(buf, p.pane) != nil {
		return unknown(crp.EInPartial)
	}
	pasted = true
	text := string(body)
	if !p.shown(text) || !p.h.claude(panePid) || p.over() || !p.guard() {
		return unknown(crp.EInPartial)
	}
	if p.h.tm.SendKey(p.pane, tmuxgate.KeyEnter) != nil {
		return unknown(crp.EInPartial)
	}
	if !p.gone(text) {
		return unknown(crp.EInStayed)
	}
	return applied
}

// shown waits until the box holds the text and nothing else, with no dialog and no mode (the check before Enter).
// 60 ms is enough for a claude in its loop; one that is held up draws the paste later (measured: a stall of 0.3 s).
func (p *plan) shown(text string) bool {
	p.h.sleep(settle)
	for until := p.h.now().Add(settleMax); ; p.h.sleep(lookEvery) {
		scr, err := p.h.tm.Look(p.pane)
		if err != nil || scr.Modes != 0 || scr.Blocked {
			return false
		}
		v := readScreen(scr.Rows, scr.CurY)
		if v.dialog {
			return false
		}
		if v.holds(text) {
			return true
		}
		if p.over() || !p.h.now().Before(until) {
			return false
		}
	}
}

// gone waits until the text left the box. A slash command may put its own panel in the place of the box.
func (p *plan) gone(text string) bool {
	for until := p.h.now().Add(goneMax); ; p.h.sleep(lookEvery) {
		scr, err := p.h.tm.Look(p.pane)
		if err != nil {
			return false
		}
		if scr.Modes == 0 {
			v := readScreen(scr.Rows, scr.CurY)
			if v.left(text) || (!v.box && text[0] == '/') {
				return true
			}
		}
		if p.over() || !p.h.now().Before(until) {
			return false
		}
	}
}
