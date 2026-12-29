package daemon

import (
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// term.pty (batch B7, vectors 51-64) lives in package term, which imports daemon and registers its handler here, like
// in.once. What the wire promises is decided in this file, by TermTable and TermGen: which gen a frame belongs to, the
// image lock, the stop behind a hole, the order of the TINACKs, TSIZE. The handler has tmux, the PTY and every time
// limit, and keeps no rule of its own about them. gen.py has the same machine; the vectors replay it.

// TermHandler serves the gens of every connection. Sub to Size come from the connection's reader: they only queue.
type TermHandler interface {
	// Sub: g begins. The handler calls g.Attached or g.End.
	Sub(g *TermGen)
	// Unsub: the client ended g (UNSUB, or a SUB on the same sid: then before Sub of the new one). Close its tmux client;
	// what is being written still gets its Done.
	Unsub(g *TermGen)
	// Ack: the client has shown the output up to o (the window).
	Ack(g *TermGen, o int64)
	// In: one accepted input; g.Begin right before its write, then g.Done. What the handler has no room for it still
	// refuses in its turn (Begin with E_BUSY), but sets in.Blob to nil here: only the handler bounds the bytes that wait.
	In(g *TermGen, in *TermIn)
	// Size: g.Take has something, once the gen is live (between its images).
	Size(g *TermGen)
	// Gone: the connection is closed. A write that runs is finished, everything else dropped.
	Gone(conn string)
	// Refuse ends every gen with TSTATE refused code (E_OFF, E_SHUTDOWN), refuses new ones and returns at once. Stop does
	// the same and returns when the running writes ended and the tmux clients are closed; the TINACKs are queued by then.
	// Resume undoes both.
	Refuse(code string)
	Stop(code string)
	Resume()
	Stats(func(k, v string))
	Heartbeat() time.Time
}

// TermEnv is what the handler gets at start.
type TermEnv struct {
	Paths Paths
	Log   *Logger
}

// TermFactory builds the handler at start.
type TermFactory func(env *TermEnv) (TermHandler, error)

var termFactory TermFactory

// RegisterTerm sets the terminal handler factory (from init of package term).
func RegisterTerm(f TermFactory) { termFactory = f }

// termExp bounds TIN.exp: no input is written later than this after it came.
const termExp = 5 * time.Second

// Violations of term.pty: BYE E_PROTO with this text (the vectors carry the first).
var (
	errTermN       = errors.New("TIN n out of order")
	errTermPaste   = errors.New("TIN k or m inside a paste")
	errTermAck     = errors.New(MsgAckAbove)
	errTermGenMax  = errors.New("gen never subscribed")
	errTermGenSid  = errors.New("gen of another sid")
	errTermSubGen  = errors.New("SUB gen not above the last one")
	errTermSub     = errors.New("bad SUB of term.pty")
	errTermSize    = errors.New("bad TSIZE")
	errTermIn      = errors.New("bad TIN")
	errTermOwed    = errors.New("too many TIN without an answer")
	errTermAckForm = errors.New("bad ACK of term.pty")
)

// termRank: when several refusals apply, the first of these groups is told.
var termRank = [][]string{
	{crp.ETermGen}, {crp.ETermHalt}, {crp.EInExpired}, {crp.EInSize, crp.EInUnsupport, crp.EInUTF8}, {crp.ETermLocked},
	{crp.EBusy}, termEndCodes, {crp.ETermPane}, {crp.EPaneMode}, {crp.ETermScroll}, {crp.ETermSeen},
}

// termEndCodes end the gen; with them the inputs that have not started get the same code.
var termEndCodes = []string{crp.ENoSession, crp.ETmuxSocket, crp.EOff, crp.EShutdown}

func termFirst(codes ...string) string {
	for _, group := range termRank {
		for _, c := range codes {
			if slices.Contains(group, c) {
				return c
			}
		}
	}
	return strings.Join(codes, "") // "" when nothing applies; an unranked code still refuses
}

// TermIn is one TIN. Its bytes never reach a log, an error or a panic: it prints as kind, length and n.
type TermIn struct {
	N    int64
	K    string // k keys, p paste, m mouse, r reply of the emulator
	Blob []byte
	More bool      // p: another piece follows
	Cont bool      // p: goes on with the paste of the piece before
	See  string    // k, p: only while the screen shows it (TIN.see); never of a Ctrl-C alone
	Saw  string    // rows of SeeDialog or SeePart, never empty with them
	Sum  string    // of the same; "" = the display had nothing to tell it by
	Exp  time.Time // cut to 5 s from the receipt

	rx       termView // the gen when the input came
	started  bool
	st, code string // the result; st "" = none yet
}

func (in TermIn) String() string   { return fmt.Sprintf("TIN %s %d B n=%d", in.K, len(in.Blob), in.N) }
func (in TermIn) GoString() string { return in.String() }

// ctrlC: the one input that passes the lock and the stop.
func (in *TermIn) ctrlC() bool { return in.K == "k" && string(in.Blob) == "\x03" }

// termOwed are inputs without a TINACK: one that has no result yet, or neighbours with the same result. A result lets go
// of the input: while an older write runs, what came behind it must not hold its bytes. (Blob itself is not cleared, the
// handler may be reading it when the gen ends.)
type termOwed struct {
	from, to int64
	in       *TermIn // nil = has its result
	st, code string
}

// termStop is the state of the input behind a hole.
type termStop int

const (
	termRuns   termStop = iota
	termHalted          // a k or p was refused or is unknown
	termAsked           // the client asked for a new image (TSIZE renew); its ACK lets the input run again
)

// termLocked is the image lock while no whole image has gone out.
const termLocked = -1

// termView is what an input is judged by, once as it came and once right before its write.
type termView struct {
	p         int64 // the image lock: termLocked, 0 = open, else the offset whose ACK opens it
	stop      termStop
	confirmed int // the pane (see bind) whose image the client has ACKed; 0 = none
	redraws   int
	ever      bool // an image of this gen was ACKed
}

// TermGen is one gen: no tmux, no time, no goroutine. Frames go to the writer under its lock, so what it decides and
// what is on the wire have one order. The methods may be called from any goroutine.
type TermGen struct {
	Conn, Sid  string
	Gen        int64
	Cols, Rows int // of the SUB
	Marker     string
	Quiet      bool

	mu              sync.Mutex
	send            func(crp.Frame)
	attached, ended bool
	closed          bool // the connection is gone: nobody is answered
	termView
	sent, acked    int64
	bind           int // counts the panes the gen was bound to
	imgBind        int // the pane of the image that started last; 0 before the first
	imgRenew       bool
	imgOpen        bool
	imgVoid        bool       // the size changed since the image started: its ACK opens nothing, another one is asked for
	last           int64      // n
	paste          bool       // a paste is open
	owed           []termOwed // at most crp.MaxTermOwed
	cols, rows     int        // last accepted
	ptyC, ptyR     int        // last taken: an image that starts is of this size
	resize         bool
	redraw         bool
	later          bool // a TSIZE renew waits until the inputs up to laterN have their result
	laterN         int64
	laterC, laterR int
}

func newTermGen(conn, sid string, gen int64, cols, rows int, send func(crp.Frame)) *TermGen {
	return &TermGen{Conn: conn, Sid: sid, Gen: gen, Cols: cols, Rows: rows, cols: cols, rows: rows,
		ptyC: cols, ptyR: rows, send: send, bind: 1,
		termView: termView{p: termLocked}}
}

func (g *TermGen) state(state, reason string) {
	h := crp.Obj{"sid": g.Sid, "gen": g.Gen, "state": state}
	if reason != "" {
		h["reason"] = reason
	}
	g.send(crp.NewFrame(crp.TSTATE, h, nil))
}

// Attached tells the client that the tmux client runs; no output may come before it.
func (g *TermGen) Attached() {
	g.mu.Lock()
	defer g.mu.Unlock()
	if !g.ended && !g.attached {
		g.attached = true
		g.state("attached", "")
	}
}

// Out sends output of 1 B to 16 KiB. start: it begins a whole image, end: it ends exactly with the last byte of one (the
// daemon holds that byte back until it knows). The first output of a gen always begins its first image. An image that is
// not of the last accepted size is never painted, the lock waits for the next one. False: the gen is not attached or has
// ended, nothing was sent.
func (g *TermGen) Out(blob []byte, start, end bool) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if !g.attached || g.ended || len(blob) == 0 || len(blob) > crp.MaxTermBlob {
		return false
	}
	h := crp.Obj{"sid": g.Sid, "gen": g.Gen}
	first := g.imgBind == 0
	switch {
	case first: // the first image carries no flag and meets no request
		g.imgBind, g.imgOpen = g.bind, true
	case start:
		g.p, g.redraw = termLocked, false
		g.redraws++
		g.imgBind, g.imgOpen, g.imgRenew = g.bind, true, g.stop == termAsked
		h["redraw"] = true
		if g.imgRenew {
			h["renew"] = true
		}
	}
	if first || start {
		g.imgVoid = false
		if g.ptyC != g.cols || g.ptyR != g.rows {
			g.imgOpen, g.redraw = false, true
		}
	}
	g.sent += int64(len(blob))
	h["o"] = g.sent
	if end && g.imgOpen {
		g.imgOpen, g.p = false, g.sent
		h["painted"] = true
	}
	g.send(crp.NewFrame(crp.TOUT, h, blob))
	return true
}

// Rebind: the active pane changed. No image confirms the new one yet; the caller sends one.
func (g *TermGen) Rebind() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.bind++
	g.confirmed = 0
}

func (g *TermGen) ack(o int64) error {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.ended {
		return nil
	}
	if o > g.sent {
		return errTermAck
	}
	g.acked = max(g.acked, o)
	if g.p > 0 && g.acked >= g.p && g.imgVoid {
		g.p = termLocked
	} else if g.p > 0 && g.acked >= g.p {
		g.p, g.confirmed, g.ever = 0, g.imgBind, true
		if g.imgRenew && g.stop == termAsked {
			g.stop = termRuns
		}
	}
	return nil
}

// recv takes one TIN in; pass = it goes on to the handler.
func (g *TermGen) recv(in *TermIn) (pass bool, err error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if len(g.owed) >= crp.MaxTermOwed {
		return false, errTermOwed
	}
	if g.ended {
		in.st, in.code = crp.InRefused, crp.ETermGen // behind what the gen still owes
		g.owe(in)
		g.flush()
		return false, nil
	}
	if in.N != g.last+1 {
		return false, errTermN
	}
	if g.paste && (in.K == "k" || in.K == "m") {
		return false, errTermPaste
	}
	g.last, in.rx = in.N, g.termView
	if in.K == "p" {
		in.Cont, g.paste = g.paste, in.More && g.stop == termRuns
	}
	g.owe(in)
	if !g.attached {
		g.settle(crp.InRefused, g.verdict(in, ""), in)
		return false, nil
	}
	return true, nil
}

// verdict is the refusal of in now ("" = none); found is what the handler found.
func (g *TermGen) verdict(in *TermIn, found string) string {
	samePane := in.rx.confirmed == g.confirmed && g.confirmed == g.bind
	var halt, locked, pane bool
	switch {
	case in.K == "r":
		locked = !g.attached
	case in.ctrlC():
		locked = !in.rx.ever
		pane = !locked && !samePane
	default:
		halt = in.rx.stop != termRuns || g.stop != termRuns
		locked = in.rx.p != 0 || g.p != 0 || in.rx.redraws != g.redraws
		pane = !samePane
	}
	codes := []string{found}
	if halt {
		codes = append(codes, crp.ETermHalt)
	}
	if locked {
		codes = append(codes, crp.ETermLocked)
	}
	if pane {
		codes = append(codes, crp.ETermPane)
	}
	return termFirst(codes...)
}

// Begin decides one input (every piece received of one paste) right before its write. "" = write it and call Done;
// else it is refused with that code and answered. found is the refusal the handler's own checks gave (""). k, p and m
// go through Begin and Done in the order of n, only r may overtake.
func (g *TermGen) Begin(found string, in ...*TermIn) string {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.closed {
		return crp.ETermGen
	}
	codes := []string{}
	for _, x := range in {
		if x.st != "" {
			return x.code // the end of the gen came first
		}
		codes = append(codes, g.verdict(x, found))
	}
	code := termFirst(codes...)
	if code != "" {
		g.settle(crp.InRefused, code, in...)
		return code
	}
	for _, x := range in {
		x.started = true
	}
	return ""
}

// Done is the result of a write that began: applied, refused (not one byte went out) or unknown. It is answered also
// after the end of the gen.
func (g *TermGen) Done(st, code string, in ...*TermIn) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.settle(st, code, in...)
}

func (g *TermGen) settle(st, code string, in ...*TermIn) {
	for _, x := range in {
		x.st, x.code = st, code
		if st != crp.InApplied && (x.K == "k" || x.K == "p") && g.stop == termRuns && !g.ended {
			g.stop, g.paste = termHalted, false
		}
	}
	g.flush()
	if g.later && !g.undecided(g.laterN) {
		g.later = false
		g.applySize(g.laterC, g.laterR, true)
	}
}

// undecided: an input up to n has no result yet.
func (g *TermGen) undecided(n int64) bool {
	return slices.ContainsFunc(g.owed, func(o termOwed) bool { return o.in != nil && o.from <= n })
}

func (g *TermGen) owe(in *TermIn) { g.owed = append(g.owed, termOwed{from: in.N, to: in.N, in: in}) }

// flush joins neighbours with the same result and answers those at the head.
func (g *TermGen) flush() {
	kept := g.owed[:0]
	for _, o := range g.owed {
		if o.in != nil && o.in.st != "" {
			o.in, o.st, o.code = nil, o.in.st, o.in.code
		}
		if n := len(kept) - 1; n >= 0 && o.in == nil && kept[n].in == nil && kept[n].st == o.st && kept[n].code == o.code && o.from == kept[n].to+1 {
			kept[n].to = o.to
		} else {
			kept = append(kept, o)
		}
	}
	clear(g.owed[len(kept):])
	g.owed = kept
	for len(g.owed) > 0 && g.owed[0].in == nil {
		o := g.owed[0]
		g.owed = g.owed[1:]
		if !g.closed {
			g.send(termAck(g.Sid, g.Gen, o.from, o.to, o.st, o.code))
		}
	}
}

func termAck(sid string, gen, from, n int64, st, code string) crp.Frame {
	h := crp.Obj{"sid": sid, "gen": gen, "from": from, "n": n, "st": st}
	if code != "" {
		h["code"] = code
	}
	return crp.NewFrame(crp.TINACK, h, nil)
}

func (g *TermGen) size(cols, rows int, renew bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	switch {
	case g.ended:
	case g.later:
		g.laterC, g.laterR = cols, rows
	case renew && g.undecided(g.last):
		g.later, g.laterN, g.laterC, g.laterR = true, g.last, cols, rows
	default:
		g.applySize(cols, rows, renew)
	}
}

func (g *TermGen) applySize(cols, rows int, renew bool) {
	same := cols == g.cols && rows == g.rows
	g.cols, g.rows = cols, rows
	if !same {
		g.resize = true
		if g.imgBind != 0 && g.p != 0 {
			g.imgVoid, g.redraw = true, true
		}
	} else if !renew {
		g.redraw = true
	}
	if renew && g.stop != termAsked {
		g.stop, g.paste, g.redraw = termAsked, false, true
	}
}

// TermTake is what the client asked for by TSIZE: first the size (Resize), then a new whole image (Redraw).
type TermTake struct {
	Cols, Rows     int
	Resize, Redraw bool
}

// Take hands over what TSIZE asked for since the last Take. Called only between the images of a gen, when the one before
// has started here: until then the requests wait here, the last size wins. A TSIZE renew may become due by a Done or a Begin.
func (g *TermGen) Take() TermTake {
	g.mu.Lock()
	defer g.mu.Unlock()
	t := TermTake{g.cols, g.rows, g.resize, g.redraw}
	g.resize, g.redraw = false, false
	g.ptyC, g.ptyR = g.cols, g.rows
	return t
}

// End ends the gen with TSTATE refused, gone or detached. Inputs that have not started are refused before it.
func (g *TermGen) End(state, reason string) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.end(state, reason)
}

func (g *TermGen) end(state, reason string) {
	if g.ended {
		return
	}
	g.ended, g.paste, g.later = true, false, false
	code := crp.ETermGen
	if state == "refused" && slices.Contains(termEndCodes, reason) {
		code = reason
	}
	for _, o := range g.owed {
		if o.in != nil && !o.in.started {
			o.in.st, o.in.code = crp.InRefused, code
		}
	}
	g.flush()
	if state != "" {
		g.state(state, reason)
	}
}

// drop: the connection is gone.
func (g *TermGen) drop() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.closed = true
	g.end("", "")
}

func (g *TermGen) isEnded() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.ended
}

// settled: ended, and every input answered.
func (g *TermGen) settled() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.ended && len(g.owed) == 0
}

// TermTable has the gens of one connection. Frame, Ack and Close come from its reader, one at a time.
type TermTable struct {
	conn string
	h    TermHandler
	send func(crp.Frame)
	now  func() time.Time
	max  int64 // the highest gen of a SUB
	mu   sync.Mutex
	gens map[int64]*TermGen // the live ones and those that still owe a TINACK
}

// NewTermTable makes the table of the connection conn.
func NewTermTable(conn string, h TermHandler, send func(crp.Frame), now func() time.Time) *TermTable {
	return &TermTable{conn: conn, h: h, send: send, now: now, gens: map[int64]*TermGen{}}
}

// find is the live gen of a frame, nil for one that ended (its frames are dropped).
func (t *TermTable) find(sid string, gen int64) (*TermGen, error) {
	if gen < 1 || gen > t.max {
		return nil, errTermGenMax
	}
	g := t.gens[gen]
	if g == nil || g.isEnded() {
		return nil, nil
	}
	if g.Sid != sid {
		return nil, errTermGenSid
	}
	return g, nil
}

// Active: a gen of this connection is attached.
func (t *TermTable) Active() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	for _, g := range t.gens {
		g.mu.Lock()
		on := g.attached && !g.ended
		g.mu.Unlock()
		if on {
			return true
		}
	}
	return false
}

// Frame takes SUB, UNSUB, TSIZE or TIN of term.pty; an error is a violation (BYE E_PROTO).
func (t *TermTable) Frame(f crp.Frame) error {
	sid, _ := crp.Str(f.Header, "sid")
	gen, _ := crp.Int(f.Header, "gen") // 0 when it is missing: never subscribed
	switch f.Type {
	case crp.SUB:
		return t.sub(f.Header, sid, gen)
	case crp.UNSUB:
		g, err := t.find(sid, gen)
		if g != nil {
			g.End("", "")
			t.h.Unsub(g)
		}
		return err
	case crp.TSIZE:
		g, err := t.find(sid, gen)
		cols, rows, ok := termDims(f.Header)
		if err == nil && !ok {
			return errTermSize
		}
		if g != nil {
			renew, _ := f.Header["renew"].(bool)
			g.size(cols, rows, renew)
			t.h.Size(g)
		}
		return err
	}
	return t.in(f, sid, gen)
}

var (
	termSawRe = regexp.MustCompile(`^[A-Za-z0-9]+([ \n][A-Za-z0-9]+)*$`)
	termSumRe = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

// seeOK: what TIN h of kind k says of the display is one of the values of FeatTermSee.
func seeOK(h crp.Obj, k string) bool {
	_, hasSee := h["see"]
	_, hasSaw := h["saw"]
	_, hasSum := h["sum"]
	see, _ := crp.Str(h, "see")
	sum, _ := crp.Str(h, "sum")
	saw, _ := crp.Str(h, "saw")
	switch {
	case !hasSee:
		return !hasSaw && !hasSum
	case k != "k" && k != "p":
		return false
	case see == crp.SeeDialog || see == crp.SeePart:
		return len(saw) <= crp.MaxTermSaw && strings.Count(saw, "\n") < crp.MaxTermSawRows && termSawRe.MatchString(saw) &&
			(!hasSum || termSumRe.MatchString(sum))
	}
	return !hasSaw && !hasSum && (see == crp.SeeBox || see == crp.SeeNone)
}

func (t *TermTable) in(f crp.Frame, sid string, gen int64) error {
	in := &TermIn{Blob: f.Blob}
	in.N, _ = crp.Int(f.Header, "n")
	in.K, _ = crp.Str(f.Header, "k")
	in.More, _ = f.Header["more"].(bool)
	if !in.ctrlC() {
		in.See, _ = crp.Str(f.Header, "see")
		in.Saw, _ = crp.Str(f.Header, "saw")
		in.Sum, _ = crp.Str(f.Header, "sum")
	}
	if !seeOK(f.Header, in.K) || in.N < 1 ||
		!slices.Contains([]string{"k", "p", "m", "r"}, in.K) || (in.More && in.K != "p") || len(in.Blob) == 0 ||
		len(in.Blob) > crp.MaxTermBlob {
		return errTermIn
	}
	exp, _ := crp.Int(f.Header, "exp")
	in.Exp = time.UnixMilli(min(exp, t.now().Add(termExp).UnixMilli()))
	if _, err := t.find(sid, gen); err != nil {
		return err
	}
	g := t.gens[gen]
	if g == nil {
		t.send(termAck(sid, gen, in.N, in.N, crp.InRefused, crp.ETermGen))
		return nil
	}
	pass, err := g.recv(in)
	if pass {
		t.h.In(g, in)
	}
	return err
}

var termMarkerRe = regexp.MustCompile(`^[A-Za-z0-9._-]{1,163}$`)

// maxTermSid is the longest session name, as for in.once.
const maxTermSid = 1024

// termSid refuses what cannot be a session name, as for in.once.
func termSid(sid string) bool {
	return sid != "" && len(sid) <= maxTermSid && !strings.ContainsFunc(sid, func(r rune) bool { return r == ':' || r < 0x20 || r == 0x7f })
}

func termDims(h crp.Obj) (cols, rows int, ok bool) {
	c, ok1 := crp.Int(h, "cols")
	r, ok2 := crp.Int(h, "rows")
	return int(c), int(r), ok1 && ok2 && c >= 20 && c <= 500 && r >= 5 && r <= 300
}

func (t *TermTable) sub(h crp.Obj, sid string, gen int64) error {
	cols, rows, ok := termDims(h)
	marker, _ := crp.Str(h, "marker")
	if _, hasSid := h["sid"]; !ok || !hasSid || !termMarkerRe.MatchString(marker) || marker == "." || marker == ".." {
		return errTermSub
	}
	if gen <= t.max {
		return errTermSubGen
	}
	t.max = gen
	g := newTermGen(t.conn, sid, gen, cols, rows, t.send)
	g.Marker = marker
	g.Quiet, _ = h["quiet"].(bool)
	if old := t.replace(g); old != nil {
		t.h.Unsub(old)
	}
	if !termSid(sid) {
		g.End("refused", crp.ENoSession)
		return nil
	}
	t.h.Sub(g)
	return nil
}

// replace puts g in, ends the live gen of its sid and forgets the ended ones that owe nothing.
func (t *TermTable) replace(g *TermGen) (old *TermGen) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for n, o := range t.gens {
		if o.Sid == g.Sid && !o.isEnded() {
			o.End("", "")
			old = o
		}
		if o.settled() {
			delete(t.gens, n)
		}
	}
	t.gens[g.Gen] = g
	return old
}

// Ack takes acks["term.pty"]: sid -> {gen, o}.
func (t *TermTable) Ack(acks crp.Obj) error {
	for sid, v := range acks {
		a, ok := v.(map[string]any)
		gen, ok1 := crp.Int(a, "gen")
		o, ok2 := crp.Int(a, "o")
		if !ok || !ok1 || !ok2 || o < 0 {
			return errTermAckForm
		}
		g, err := t.find(sid, gen)
		if err != nil {
			return err
		}
		if g == nil {
			continue
		}
		if err := g.ack(o); err != nil {
			return err
		}
		t.h.Ack(g, o)
	}
	return nil
}

// Close: the connection is closed; nobody is answered any more.
func (t *TermTable) Close() {
	for _, g := range t.gens {
		g.drop()
	}
	t.h.Gone(t.conn)
}

// Redrawn: a new image has begun since in came, whether the client has it by now or not.
func (g *TermGen) Redrawn(in *TermIn) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	return in.rx.redraws != g.redraws
}

// Trace is the image lock (0 = open) and the stop of the input ("no" = it runs), in the words of the vectors; live = the gen
// has not ended. A handler may ask it before the work of a write; what decides is Begin.
func (g *TermGen) Trace() (p int64, stop string, live bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.p, [...]string{"no", "halted", "asked"}[g.stop], !g.ended
}

// TermRank is the order in which refusals are told when several apply.
func TermRank() [][]string { return termRank }
