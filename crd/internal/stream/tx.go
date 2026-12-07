package stream

import (
	"errors"
	"os"
	"regexp"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// TxPoll is streamd's poll interval; crd keeps it (it MAY use inotify but MUST NOT change what is sent, §4.6).
const TxPoll = time.Second

// Watch limits (dodatek 2 P1.3): a SUB tx of a wid the connection already watches replaces that watch (its window
// carries over, review N-2); a new wid beyond these refuses that SUB only (ERR{E_BUSY, re:"SUB", st:"tx", wid},
// review N-3: the client leaves that wid on streamd), the connection and its other watches live on. The wid goes
// into every TX header, so it is short and plain.
const (
	MaxTxWatchesPerConn = 64
	MaxTxWatchesHost    = 256
	MaxWidLen           = 128
)

var widRe = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

type txWatch struct {
	c     daemon.Conn
	wid   string
	uuid  string
	path  string
	gz    bool
	model TxWatch
	pend  *TxRange // what of the delta is still to send: its pieces are cut lazily, one per send (review advB F1)
	sentO []sentPiece
	sentB int64
}

type sentPiece struct {
	o, n int64
}

// txProvider is the tx stream (spec §4.6).
type txProvider struct {
	p       daemon.Paths
	log     *daemon.Logger
	mu      sync.Mutex
	watches map[string]map[string]*txWatch // conn -> wid -> watch
	off     atomic.Bool
	hb      atomic.Int64
	kick    chan struct{}
	// odd: transcript paths found holding no regular file of this uid, with the time of the last poll that found it so.
	// A path is logged once per streak, whichever watch (or how many re-SUBs) polls it (review S-4); a poll that finds
	// anything else there ends the streak, so the next one is logged again (D-2). Entries of paths no watch polls are
	// pruned after oddKeep.
	odd map[string]time.Time
	// test seams (nil in production): afterSnapshot between the poll's snapshot of the watches and their reads,
	// afterScan between a watch's scan and its use under t.mu (D-5), beforeOpen right before a transcript's open.
	afterSnapshot func()
	afterScan     func()
	beforeOpen    func(path string)
}

// oddKeep is how long a logged irregular transcript path is remembered after no watch polls it any more.
const oddKeep = time.Minute

// current reports whether w is still the watch of its wid (t.mu held): a re-SUB or UNSUB after the poll's snapshot
// replaced or removed it, and a replaced watch that still sent would open a second window for the wid (review N-2).
func (t *txProvider) current(w *txWatch) bool { return t.watches[w.c.ID()][w.wid] == w }

func newTx(env *daemon.Env) (daemon.Stream, error) {
	t := &txProvider{p: env.Paths, log: env.Log, watches: map[string]map[string]*txWatch{}, kick: make(chan struct{}, 1),
		odd: map[string]time.Time{}}
	t.hb.Store(time.Now().UnixNano())
	return t, nil
}

func (t *txProvider) Name() string          { return "tx" }
func (t *txProvider) Feats() []string       { return []string{"tx", "gzip"} }
func (t *txProvider) Info() (crp.Obj, bool) { return nil, false }
func (t *txProvider) SetOff(off bool)       { t.off.Store(off) }
func (t *txProvider) Heartbeat() time.Time  { return time.Unix(0, t.hb.Load()) }
func (t *txProvider) Gone(c daemon.Conn)    { t.mu.Lock(); delete(t.watches, c.ID()); t.mu.Unlock() }
func (t *txProvider) Stats(add func(k, v string)) {
	t.mu.Lock()
	n := 0
	for _, m := range t.watches {
		n += len(m)
	}
	t.mu.Unlock()
	add("tx_watches", strconv.Itoa(n))
}

// Sub is streamd's watch: the path is resolved once, here (streamd.py:55-58).
func (t *txProvider) Sub(c daemon.Conn, h crp.Obj) (string, error) {
	wid, ok1 := crp.Str(h, "wid")
	uuid, ok2 := crp.Str(h, "uuid")
	off, ok3 := crp.Int(h, "off")
	if v, ok := h["off"].(int64); ok && v < 0 {
		off, ok3 = v, true
	}
	if !ok1 || !ok2 || !ok3 || wid == "" {
		return "", errors.New("SUB tx needs wid, uuid and off")
	}
	if !widRe.MatchString(wid) {
		return "", errors.New("SUB tx: wid is not 1-128 of [A-Za-z0-9._-]")
	}
	if !ValidUUID(uuid) {
		return "", errors.New("SUB tx: uuid is not a uuid")
	}
	enc, _ := crp.Str(h, "enc")
	switch enc {
	case "", "none":
	case "gzip":
		if !c.Feat("gzip") {
			return "", errors.New("SUB tx enc gzip without the gzip feature")
		}
	default:
		return "", errors.New("SUB tx: unknown enc")
	}
	cwd, _ := crp.Str(h, "cwd")
	w := &txWatch{c: c, wid: wid, uuid: uuid, gz: enc == "gzip", model: TxWatch{Off: off},
		path: ResolveTranscript(t.p.Home, t.p.Projects, cwd, uuid)}
	t.mu.Lock()
	m := t.watches[c.ID()]
	if _, again := m[wid]; !again {
		total := 0
		for _, x := range t.watches {
			total += len(x)
		}
		if len(m) >= MaxTxWatchesPerConn || total >= MaxTxWatchesHost {
			t.mu.Unlock()
			return "", &daemon.SubRefused{Code: crp.EBusy, Msg: "watch limit", Extra: crp.Obj{"wid": wid}}
		}
	}
	if m == nil {
		m = map[string]*txWatch{}
		t.watches[c.ID()] = m
	}
	if old := m[wid]; old != nil {
		// the 2 MiB window belongs to the wid, not to one SUB: what the old watch sent and the client has not
		// acknowledged still counts, so a re-SUB in a loop never opens a new window (review N-2)
		w.sentO, w.sentB = old.sentO, old.sentB
	}
	m[wid] = w
	t.mu.Unlock()
	select {
	case t.kick <- struct{}{}:
	default:
	}
	return "", nil
}

func (t *txProvider) Unsub(c daemon.Conn, h crp.Obj) {
	wid, _ := crp.Str(h, "wid")
	t.mu.Lock()
	delete(t.watches[c.ID()], wid)
	t.mu.Unlock()
}

// Ack gets the ACK's tx map {wid: o}: everything up to o is acknowledged (flow control, spec §2.6).
func (t *txProvider) Ack(c daemon.Conn, a crp.Obj) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	for wid, v := range a {
		o, ok := v.(int64)
		if !ok {
			return errors.New("ACK.tx value is not an offset")
		}
		w := t.watches[c.ID()][wid]
		if w == nil {
			continue
		}
		i := 0
		for i < len(w.sentO) && w.sentO[i].o <= o {
			w.sentB -= w.sentO[i].n
			i++
		}
		w.sentO = w.sentO[i:]
		t.flush(w)
	}
	return nil
}

// open opens a transcript for reading: never blocking and only a regular file of this uid (review R-1: a FIFO
// stopped tx for every device). In test mode through daemon.OpenBeneath (review R-4): below the test root, no link
// on the way out of it even while the open runs, never through a final link (review A-F17). In production a final
// link is followed, like streamd (the path comes from a glob of ~/.claude/projects).
func (t *txProvider) open(path string) (*os.File, error) {
	if t.beforeOpen != nil {
		t.beforeOpen(path)
	}
	if t.p.Test {
		return regularBeneath(t.p, path)
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	return keepRegular(f)
}

// noteOdd logs an irregular transcript path once per streak (S-4, D-2): anything but errNotRegular (a regular file,
// or nothing there) ends the path's streak, like a follower's (evsrc open).
func (t *txProvider) noteOdd(w *txWatch, err error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if !errors.Is(err, errNotRegular) {
		delete(t.odd, w.path)
		return
	}
	if _, logged := t.odd[w.path]; logged {
		t.odd[w.path] = time.Now()
		return
	}
	t.odd[w.path] = time.Now()
	t.log.Log("tx-not-regular", "wid", w.wid, "why", "transcript not a regular file")
}

// pruneOdd forgets logged paths that no watch has polled for oddKeep (t.mu held).
func (t *txProvider) pruneOdd(now time.Time) {
	for p, at := range t.odd {
		if now.Sub(at) > oddKeep {
			delete(t.odd, p)
		}
	}
}

// flush sends the pending delta's pieces while the watch has fewer than 2 MiB unacknowledged (always at least one
// piece). Each piece is cut from the pending range and its bytes are read here, when it is sent (RangePieces' pieces,
// one at a time): a watch holds the range and at most the window, never the delta nor a list of its pieces (review
// A-F7, advB F1: a resume into a sparse file of 128 GiB would list 2.8 million pieces). A
// piece that cannot be read any more (the file shrank or went away) drops the rest of the delta and the watch starts
// over from offset 0 with reset, like streamd on a truncated file.
func (t *txProvider) flush(w *txWatch) {
	var f *os.File
	defer func() {
		if f != nil {
			f.Close()
		}
	}()
	for w.pend != nil {
		r := *w.pend
		o := min(r.F+crp.Piece, r.O)
		if w.sentB != 0 && w.sentB+(o-r.F) > daemon.MaxUnackedTxBytes {
			return
		}
		p := TxPiece{F: r.F, O: o, Reset: r.Reset, More: o < r.O}
		var err error
		if f == nil {
			f, err = t.open(w.path)
		}
		if err == nil {
			p.Bytes = make([]byte, p.O-p.F)
			err = readFull(f, p.Bytes, p.F)
		}
		if err != nil {
			w.pend = nil
			w.model.Off, w.model.pendingReset = 0, true
			return
		}
		w.pend = nil
		if p.More {
			w.pend = &TxRange{F: o, O: r.O}
		}
		w.c.Send(TxFrame(w.wid, w.uuid, p, w.gz))
		w.sentO = append(w.sentO, sentPiece{p.O, p.O - p.F})
		w.sentB += p.O - p.F
	}
}

func (t *txProvider) pollAll() {
	t.mu.Lock()
	var ws []*txWatch
	for _, m := range t.watches {
		for _, w := range m {
			ws = append(ws, w)
		}
	}
	t.pruneOdd(time.Now())
	t.mu.Unlock()
	if t.afterSnapshot != nil {
		t.afterSnapshot()
	}
	for _, w := range ws {
		t.poll(w)
	}
}

// poll is one watch's poll. The scan for newlines (PollRange, at most txScanBudget per direction) runs on a copy of
// the watch's model without t.mu, so a transcript with a giant hole or line never holds up Sub, Ack or the other
// watches (review N-4); its result is used only when the watch is still the current one for its wid and its model
// did not change meanwhile (a re-SUB or UNSUB, or a failed flush from an Ack), else it is dropped and the next poll
// scans again (review N-2, D-5).
func (t *txProvider) poll(w *txWatch) {
	t.mu.Lock()
	busy, model := w.pend != nil || !t.current(w), w.model
	t.mu.Unlock()
	if busy {
		return
	}
	f, err := t.open(w.path)
	t.noteOdd(w, err)
	if err != nil {
		return // streamd: getsize failure = continue, the watch stays
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return
	}
	next := model
	r, err := next.PollRange(st.Size(), f)
	if t.afterScan != nil {
		t.afterScan()
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if !t.current(w) || w.model != model || w.pend != nil {
		return // replaced, removed or changed after the snapshot: its wid's window belongs to the new watch
	}
	if err != nil {
		return
	}
	w.model = next
	if r != nil && r.O > r.F {
		w.pend = r
		t.flush(w)
	}
}

func (t *txProvider) Start(stop <-chan struct{}) {
	tk := time.NewTicker(TxPoll)
	defer tk.Stop()
	for {
		t.hb.Store(time.Now().UnixNano())
		if !t.off.Load() {
			t.pollAll()
		}
		select {
		case <-stop:
			return
		case <-tk.C:
		case <-t.kick:
		}
	}
}
