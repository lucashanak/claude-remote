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
// carries over with the same uuid, review N-2; see Sub); a new wid beyond these refuses that SUB only (ERR{E_BUSY, re:"SUB", st:"tx", wid},
// review N-3: the client leaves that wid on streamd), the connection and its other watches live on. The wid goes
// into every TX header, so it is short and plain.
const (
	MaxTxWatchesPerConn = 128 // a watch per session of the box (crd 0.2.3; 64 before)
	MaxTxWatchesHost    = 512 // four clients of that many (256 before)
	MaxWidLen           = 128
	// MaxTxConnBytes bounds what one connection's tx watches have sent and the client has not acknowledged, summed,
	// the windows a re-SUB with another uuid, an UNSUB or a reset took from their watch included (txProvider.retired,
	// RTG-2, RAGb-1). It is what an RPC's answer waits behind: the writer puts RPCRES before TX only in its own queue,
	// and what already left for the shim, sshd and the channel window nothing overtakes. Three pieces (crd 0.2.2,
	// measured with TxBurstMeasureTest over 1 Mbit/s: probe p95 0.9-1.0 s, 16 MiB gave 11-13 s). They also fit the
	// buffers on the way, so a write never waits for the link: 0.2.1 closed the connection (write-timeout) after an
	// outage of 6 s during a catch-up and on any link below ~50 kB/s. The price is a catch-up of at most this per
	// round trip of an ACK (480 kB/s at 300 ms).
	// The cap is hard, with one exception: while no piece of a current watch is in flight, one piece goes whatever the
	// retired windows sum up to. Without it a connection whose bytes in flight are all retired would stall for good:
	// no current piece, no ACK, no proof. 0.2.1 let every watch with an empty window send a piece over the cap
	// (RAG-2): with 51 watches that was 2.4 MiB. No watch waits for good behind the others without that either: the
	// flusher takes the watches in map order, and every ACK frees room for whichever comes first.
	//
	// It is the connection's bulk cap (daemon.DefaultBulkCap), which crd.env may lower (daemon.BulkCapEnv).
	MaxTxConnBytes = daemon.DefaultBulkCap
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
	win   *txWindow
	// reading: a piece of this watch is reserved and being read and packed without t.mu (crd 0.2.1, RKG-1); nobody
	// else cuts a piece of it meanwhile, so its pieces go out in order.
	reading bool
	// ackBeyond: an ACK above the window's topO was logged for this watch (once per watch).
	ackBeyond bool
}

// txWindow is what a watch sent and the client has not acknowledged (the 2 MiB window). It belongs to the wid: a
// re-SUB of the same uuid takes it over whole, topO included (review N-2, dodatek B2bc-2 V3/G4).
type txWindow struct {
	sentO []sentPiece
	sentB int64
	// topO is the highest o this window has sent (or took over with it). An ACK of the wid above it is not of this
	// window and is ignored (crd 0.2.1, RKG-3/RAG-3: a late ACK of an old file or of the base before a reset freed the
	// new window). This is a partial defence only, never a full one: an old ACK at or below topO still frees what it
	// covers (a re-SUB of the same wid cannot be told from its predecessor by an offset; telling them apart needs a
	// generation of the watch in the ACK, a wire change outside 0.2.1). Which wid a SUB uses is the client's choice:
	// a client that never SUBs one wid twice on a connection (the app's CT, `<sessionId>.<gen>` with a new gen for
	// every SUB) does not need it.
	topO int64
}

type sentPiece struct {
	o, n int64
	seq  uint64 // the provider's reservation order (retired windows)
	sent bool   // queued to the writer; false while it is still being read (reserved)
}

// retiredWin holds windows taken from their watches by a re-SUB with another uuid, an UNSUB or a reset (crd 0.2.1,
// RTG-2, RAGb-1): their pieces may still be in the writer's queue, so their bytes stay in the connection's sum until a
// piece reserved after them (seq greater) is acknowledged — the writer sends tx frames in order, so then they all went
// out — or Gone. A connection keeps at most maxRetired entries, in the order of their seq (RKGc-1/RAGc-1); one more
// merges the two oldest into one with the later seq, so a merge only delays a release, it never brings one forward
// (memory O(1) per connection, connSentB O(watches); RAGb-3/RKGb-1). An entry goes as soon as a piece reserved after
// it is acknowledged, so a client that rotates once per round trip and acknowledges one round trip late keeps them
// released; only more than maxRetired retirements within one round trip delay the oldest of them until the ACK of a
// piece reserved after the later one they were merged into. The bytes are those of each window when it was retired;
// a piece of it that was still being read then is never sent (the flush gives it back to the window, not to this
// sum) and counts here until the release.
type retiredWin struct {
	sentB int64
	seq   uint64 // t.seq at the (latest) retirement it holds
}

const maxRetired = 8

// unreserve gives a reserved piece that was never sent back to its window (t.mu held).
func (win *txWindow) unreserve(seq uint64) {
	for i, p := range win.sentO {
		if p.seq == seq {
			win.sentB -= p.n
			win.sentO = append(win.sentO[:i:i], win.sentO[i+1:]...)
			return
		}
	}
}

// txProvider is the tx stream (spec §4.6).
type txProvider struct {
	p       daemon.Paths
	log     *daemon.Logger
	cap     int64                  // the connection's bulk cap
	term    func(daemon.Conn) bool // it has a terminal attached: at most one piece in flight
	mu      sync.Mutex
	watches map[string]map[string]*txWatch // conn -> wid -> watch
	retired map[string][]retiredWin        // conn -> windows still in flight that no watch holds, seq ascending (RTG-2)
	seq     uint64                         // reservations so far (t.mu)
	off     atomic.Bool
	hb      atomic.Int64
	kick    chan struct{}
	// The flusher that sends what an ACK let through, on its own goroutine (crd 0.2.1, KCH-14): the ACK is dispatched
	// under the connection's dispatchMu, and reading and gzipping up to 2 MiB per watch there held up the connection's
	// RPCs and every other frame behind it. The flusher reads and gzips without t.mu too (RKG-1), so the next ACK, SUB
	// or UNSUB of any connection does not wait for it. flushMu guards flushing/flushAgain; flushWG is for the tests.
	flushMu    sync.Mutex
	flushing   bool
	flushAgain bool
	flushWG    sync.WaitGroup
	// odd: transcript paths found holding no regular file of this uid, with the time of the last poll that found it so.
	// A path is logged once per streak, whichever watch (or how many re-SUBs) polls it (review S-4); a poll that finds
	// anything else there ends the streak, so the next one is logged again (D-2). Entries of paths no watch polls are
	// pruned after oddKeep.
	odd map[string]time.Time
	// test seams (nil in production): afterSnapshot between the poll's snapshot of the watches and their reads,
	// afterScan between a watch's scan and its use under t.mu (D-5), beforeOpen right before a transcript's open,
	// beforeRead between the flush's open and its read of a reserved piece (RTGb-1).
	afterSnapshot func()
	afterScan     func()
	beforeOpen    func(path string)
	beforeRead    func(path string)
	// afterFlushPass: between the flusher's pass over the watches and its look for another kick (test seam).
	afterFlushPass func()
}

// oddKeep is how long a logged irregular transcript path is remembered after no watch polls it any more.
const oddKeep = time.Minute

// current reports whether w is still the watch of its wid (t.mu held): a re-SUB or UNSUB after the poll's snapshot
// replaced or removed it, and a replaced watch that still sent would open a second window for the wid (review N-2).
func (t *txProvider) current(w *txWatch) bool { return t.watches[w.c.ID()][w.wid] == w }

func newTx(env *daemon.Env) (daemon.Stream, error) {
	t := &txProvider{p: env.Paths, log: env.Log, cap: txConnCap, term: env.TermActive, watches: map[string]map[string]*txWatch{}, kick: make(chan struct{}, 1),
		odd: map[string]time.Time{}, retired: map[string][]retiredWin{}}
	if env.BulkCap > 0 {
		t.cap = env.BulkCap
	}
	t.hb.Store(time.Now().UnixNano())
	return t, nil
}

func (t *txProvider) Name() string          { return "tx" }
func (t *txProvider) Feats() []string       { return []string{"tx", "gzip"} }
func (t *txProvider) Info() (crp.Obj, bool) { return nil, false }
func (t *txProvider) SetOff(off bool)       { t.off.Store(off) }
func (t *txProvider) Heartbeat() time.Time  { return time.Unix(0, t.hb.Load()) }
func (t *txProvider) Gone(c daemon.Conn) {
	t.mu.Lock()
	delete(t.watches, c.ID())
	delete(t.retired, c.ID())
	t.mu.Unlock()
}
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
		path: ResolveTranscript(t.p.Home, t.p.Projects, cwd, uuid), win: &txWindow{}}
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
	if old := m[wid]; old != nil && old.uuid == uuid {
		// the 2 MiB window belongs to the wid, not to one SUB: what the old watch sent and the client has not
		// acknowledged still counts, so a re-SUB in a loop never opens a new window (review N-2); its topO comes with
		// it, else every rightful ACK of the carried pieces would be above topO and a full window stood for good (G4)
		w.win = old.win
	} else if old != nil {
		// Not across a change of uuid (crd 0.2.1, KCK-4/KCH-3): a carried window stood the new watch for good when the
		// client acknowledged the old file's pieces by offsets the new file never reached (the probe's 0 B in 6 s). The
		// old window's pieces may still wait in the writer's queue: they stay in the connection's sum (RTG-2)
		t.retire(c.ID(), old.win)
	}
	m[wid] = w
	t.mu.Unlock()
	select {
	case t.kick <- struct{}{}:
	default:
	}
	return "", nil
}

// Unsub removes the watch. Its window is retired like the one a re-SUB with another uuid replaces (crd 0.2.1, RAGb-1,
// dodatek B2bc-3 W7): its pieces may still wait in the writer's queue and the client sends no ACK for a wid it gave
// up, so the bytes stay in the connection's sum until written — else closing and reopening the tabs got round the
// cap (67 MB in flight with no ACK in the review's probe). A watch held back by the cap goes on once a piece reserved
// after the UNSUB is acknowledged: a watch whose window is empty (a new SUB, or one whose pieces were all
// acknowledged) always gets that piece. The flusher is still kicked when the window had bytes in flight (W7), as a
// safeguard only: after W7 the UNSUB frees nothing by itself, so the kick has nothing to let through (RAGc-2).
func (t *txProvider) Unsub(c daemon.Conn, h crp.Obj) {
	wid, _ := crp.Str(h, "wid")
	t.mu.Lock()
	old := t.watches[c.ID()][wid]
	delete(t.watches[c.ID()], wid)
	freed := old != nil && old.win.sentB > 0
	if old != nil {
		t.retire(c.ID(), old.win)
	}
	t.mu.Unlock()
	if freed {
		t.kickFlush()
	}
}

// retire keeps a window that no watch holds any more in the connection's sum (t.mu held), see retiredWin. An empty
// window is not kept: an entry for it would only delay the release of the others.
func (t *txProvider) retire(conn string, win *txWindow) {
	if win.sentB > 0 {
		rs := append(t.retired[conn], retiredWin{win.sentB, t.seq})
		if len(rs) > maxRetired { // the two oldest become one with the later seq: released later, never earlier
			rs[1].sentB += rs[0].sentB
			rs = append(rs[:0], rs[1:]...)
		}
		t.retired[conn] = rs
	}
}

// Ack gets the ACK's tx map {wid: o}: everything up to o is acknowledged (flow control, spec §2.6). An o above what
// the wid's window has sent (topO) is ignored, logged once per watch (tx-ack-beyond, RKG-3).
func (t *txProvider) Ack(c daemon.Conn, a crp.Obj) error {
	err := t.ack(c, a)
	t.kickFlush()
	return err
}

func (t *txProvider) ack(c daemon.Conn, a crp.Obj) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	var proof uint64 // the latest reservation among the sent pieces this ACK acknowledged
	defer func() { t.release(c.ID(), proof) }()
	for wid, v := range a {
		o, ok := v.(int64)
		if !ok {
			return errors.New("ACK.tx value is not an offset")
		}
		w := t.watches[c.ID()][wid]
		if w == nil {
			continue
		}
		win := w.win
		if o > win.topO {
			if !w.ackBeyond {
				w.ackBeyond = true
				t.log.Log("tx-ack-beyond", "wid", wid, "o", o, "top", win.topO)
			}
			continue
		}
		i := 0
		for i < len(win.sentO) && win.sentO[i].o <= o && win.sentO[i].sent {
			win.sentB -= win.sentO[i].n
			proof = max(proof, win.sentO[i].seq)
			i++
		}
		win.sentO = win.sentO[i:]
	}
	return nil
}

// release drops the connection's retired windows whose pieces have all been written: those retired before the
// acknowledged piece proof was reserved (seq less; t.mu held).
func (t *txProvider) release(conn string, proof uint64) {
	rs := t.retired[conn]
	i := 0
	for i < len(rs) && rs[i].seq < proof {
		i++
	}
	switch {
	case i == len(rs):
		delete(t.retired, conn)
	case i > 0:
		t.retired[conn] = append(rs[:0], rs[i:]...)
	}
}

// kickFlush has the pending deltas sent on a goroutine of its own, not in the caller (Ack runs under the connection's
// dispatchMu). At most one flusher runs; a kick that arrives while it does makes it go round once more, so none is lost.
func (t *txProvider) kickFlush() {
	t.flushMu.Lock()
	if t.flushing {
		t.flushAgain = true
		t.flushMu.Unlock()
		return
	}
	t.flushing = true
	t.flushMu.Unlock()
	t.flushWG.Add(1)
	go func() {
		defer t.flushWG.Done()
		for {
			t.mu.Lock()
			var ws []*txWatch
			for _, m := range t.watches {
				for _, w := range m {
					if w.pend != nil && !w.reading {
						ws = append(ws, w)
					}
				}
			}
			t.mu.Unlock()
			for _, w := range ws {
				t.flush(w)
			}
			if t.afterFlushPass != nil {
				t.afterFlushPass()
			}
			t.flushMu.Lock()
			if t.flushAgain {
				t.flushAgain = false
				t.flushMu.Unlock()
				continue
			}
			t.flushing = false
			t.flushMu.Unlock()
			return
		}
	}()
}

// connSentB is what the connection's watches, and the windows retired from them, have sent and not had acknowledged
// (t.mu held).
func (t *txProvider) connSentB(c daemon.Conn) (cur, all int64) {
	for _, x := range t.watches[c.ID()] {
		cur += x.win.sentB
	}
	all = cur
	for _, r := range t.retired[c.ID()] {
		all += r.sentB
	}
	return cur, all
}

// txConnCap is the cap when crd.env sets none: MaxTxConnBytes (the tests change it).
var txConnCap int64 = MaxTxConnBytes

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
// piece), t.mu not held. Each piece is cut from the pending range and its bytes are read here, when it is sent
// (RangePieces' pieces, one at a time): a watch holds the range and at most the window, never the delta nor a list of
// its pieces (review A-F7, advB F1: a resume into a sparse file of 128 GiB would list 2.8 million pieces). Under t.mu
// only the reservation (crd 0.2.1, RKG-1): the piece is cut, counted in the window and the connection's sum, and the
// watch marked reading; the read and the gzip run without t.mu, and the piece is sent only if the watch is still the
// current one for its wid, else the reservation goes back to the window it was taken from. A piece that cannot be
// read any more (the file shrank or went away) drops the rest of the delta and the watch starts over from offset 0
// with reset, like streamd on a truncated file, with a new window (G6).
func (t *txProvider) flush(w *txWatch) {
	var f *os.File
	defer func() {
		if f != nil {
			f.Close()
		}
	}()
	for {
		t.mu.Lock()
		p, win, seq, ok := t.reserve(w)
		t.mu.Unlock()
		if !ok {
			return
		}
		var err error
		if f == nil {
			f, err = t.open(w.path)
		}
		var fr crp.Frame
		if err == nil {
			p.Bytes = make([]byte, p.O-p.F)
			if t.beforeRead != nil {
				t.beforeRead(w.path)
			}
			if err = readFull(f, p.Bytes, p.F); err == nil {
				fr = TxFrame(w.wid, w.uuid, p, w.gz)
			}
		}
		t.mu.Lock()
		w.reading = false
		if !t.current(w) || err != nil {
			win.unreserve(seq)
			if t.current(w) {
				w.pend = nil
				w.model.Off, w.model.pendingReset = 0, true
				t.retire(w.c.ID(), w.win)
				w.win = &txWindow{}
			}
			t.mu.Unlock()
			return
		}
		for i := len(win.sentO) - 1; i >= 0; i-- {
			if win.sentO[i].seq == seq {
				win.sentO[i].sent = true
				break
			}
		}
		win.topO = max(win.topO, p.O)
		w.c.Send(fr)
		t.mu.Unlock()
	}
}

// capOf is the bulk cap of c now: a key waits behind the bulk on the way.
func (t *txProvider) capOf(c daemon.Conn) int64 {
	if t.term != nil && t.term(c) {
		return min(t.cap, crp.Piece)
	}
	return t.cap
}

// reserve cuts the next piece of w's pending delta when its window and the connection's cap allow it (t.mu held).
// The cap holds back only a watch that has something in flight (RAG-2): one with an empty window gets its piece.
func (t *txProvider) reserve(w *txWatch) (TxPiece, *txWindow, uint64, bool) {
	if w.reading || w.pend == nil || !t.current(w) {
		return TxPiece{}, nil, 0, false
	}
	r := *w.pend
	o := min(r.F+crp.Piece, r.O)
	n := o - r.F
	win := w.win
	if win.sentB != 0 && win.sentB+n > daemon.MaxUnackedTxBytes {
		return TxPiece{}, nil, 0, false
	}
	if cur, all := t.connSentB(w.c); cur != 0 && all+n > t.capOf(w.c) {
		return TxPiece{}, nil, 0, false // the connection's own cap; an ACK sends this one on (also one that proves retired windows written)
	}
	p := TxPiece{F: r.F, O: o, Reset: r.Reset, More: o < r.O}
	w.pend = nil
	if p.More {
		w.pend = &TxRange{F: o, O: r.O}
	}
	t.seq++
	win.sentO = append(win.sentO, sentPiece{o: o, n: n, seq: t.seq})
	win.sentB += n
	w.reading = true
	return p, win, t.seq, true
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
// scans again (review N-2, D-5). A watch with a delta still pending is not scanned: its delta is tried again (crd
// 0.2.1, RAG-1: a watch held back by the connection's cap is not left to wait for a kick alone).
func (t *txProvider) poll(w *txWatch) {
	t.mu.Lock()
	gone, busy, pending, model := !t.current(w), w.reading, w.pend != nil, w.model
	t.mu.Unlock()
	if gone || busy {
		return
	}
	if pending {
		t.flush(w)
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
	// the file is shorter than what was sent: a new base (reset), whose offsets say nothing of the old window's
	// pieces; the window starts over (G6, dodatek B2bc-2 V3 T1). Not the tail window of off == 0: the same base.
	shrank := model.Off > 0 && st.Size() < model.Off
	r, err := next.PollRange(st.Size(), f)
	if t.afterScan != nil {
		t.afterScan()
	}
	t.mu.Lock()
	if !t.current(w) || w.model != model || w.pend != nil || w.reading || err != nil {
		t.mu.Unlock()
		return // replaced, removed or changed after the snapshot: its wid's window belongs to the new watch
	}
	w.model = next
	if shrank {
		t.retire(w.c.ID(), w.win)
		w.win = &txWindow{}
	}
	send := r != nil && r.O > r.F
	if send {
		w.pend = r
	}
	t.mu.Unlock()
	if send {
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
