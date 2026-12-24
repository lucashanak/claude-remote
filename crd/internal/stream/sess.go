package stream

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// SessPoll is the sess poll interval while somebody subscribes (spec §4.5).
const SessPoll = 2 * time.Second

// MaxRowField bounds name and cmd of a sess row (dodatek 2 P1.1). cmd is argv[0] of the pane's foreground process,
// unbounded and written by anything that runs in a session: it is cut at a UTF-8 boundary (erratum: no `trunc` flag).
// The name is the client's key of the table and is never cut (review N-7: two long names with a common prefix would
// become one row): a session whose name is longer is left out of the table and logged (`sess name too long`).
const MaxRowField = 256

// Header limits of sess frames (dodatek 1 A4 = review N-9). A SNAP's header carries the whole table: over
// SessSnapMax it fits no connection with the smallest maxFrame (frame length 4 + header), so the subscription is
// refused with ERR{E_OUTPUT, re:"SUB", st:"sess"} (an implicit UNSUB, the client stays on Stage A) instead of a
// frame the writer would refuse with BYE E_FRAME. The ops of one poll go out as several EV items, each header at most
// SessEvMax (spec §2.6: SHOULD stay far below the frame limit).
const (
	SessSnapMax = crp.MinMaxFrame - 4
	SessEvMax   = 16 << 10
	// sessRefusedMsg is ERR.msg of a refused sess subscription.
	sessRefusedMsg = "sess table over 64 KiB"
	// maxArgv bounds the read of /proc/<pid>/cmdline: one argument is at most MAX_ARG_STRLEN (128 KiB).
	maxArgv = 128 << 10
)

// Row is one sess row {name, created, clients, panePid, cmd, dead}. B1a holds no tmux clients of its own, so
// clients is session_attached as tmux reports it.
type Row struct {
	Name    string
	Created int64
	Clients int64
	PanePid int64
	Cmd     string
	Dead    bool
}

func (r Row) obj() crp.Obj {
	return crp.Obj{"name": validName(r.Name), "created": r.Created, "clients": r.Clients,
		"panePid": r.PanePid, "cmd": daemon.TruncUTF8(r.Cmd, MaxRowField), "dead": r.Dead}
}

// validName is the name as it goes out: valid UTF-8 (tmux escapes control characters and invalid bytes itself; this
// is the backstop), never cut.
func validName(n string) string { return strings.ToValidUTF8(n, "\uFFFD") }

// identity of the tmux server behind the guarded socket: listener inode, server pid and its start time.
type identity struct {
	inode, start string
	pid          int64
}

// sessProvider is the sess stream (spec §4.5). It never starts, kills or changes anything in tmux: it reads
// list-sessions and list-panes through the gate, only while a connection subscribes and crd.off is absent.
type sessProvider struct {
	p       daemon.Paths
	log     *daemon.Logger
	seq     *seqStream
	gate    *tmuxgate.Gate
	every   time.Duration
	mu      sync.Mutex
	table   map[string]Row
	known   bool // a table has been read
	held    map[string]bool
	id      identity
	pidOK   bool
	off     atomic.Bool
	waiting map[string]waitSub
	hb      atomic.Int64
	kick    chan struct{}
	failing atomic.Bool
	long    int                                     // sessions left out for a name over MaxRowField in the last read
	readFn  func() (map[string]Row, identity, bool) // test seam; default read
	cmdFn   func(panePid int64) string              // test seam; default paneCmd
}

type waitSub struct {
	c daemon.Conn
	p *Pos
}

func newSess(env *daemon.Env) (daemon.Stream, error) {
	r := NewRing(env.Ep, SessRingDiff, 0)
	r.Now = env.Now
	s := &sessProvider{p: env.Paths, log: env.Log, seq: newSeqStream("sess", r), every: SessPoll, table: map[string]Row{},
		waiting: map[string]waitSub{}, kick: make(chan struct{}, 1)}
	s.readFn, s.cmdFn = s.read, paneCmd
	s.gate = &tmuxgate.Gate{Sock: env.Paths.TmuxSock, Allowed: env.Paths.UnderRoot}
	if env.Paths.Test {
		if ms, err := strconv.Atoi(os.Getenv("CRD_TEST_SESS_MS")); err == nil && ms > 0 {
			s.every = time.Duration(ms) * time.Millisecond
		}
	}
	s.seq.itemFrame = func(it Item) crp.Frame {
		return crp.NewFrame(crp.EV, crp.Obj{"st": "sess", "ep": r.Ep, "seq": it.Seq, "ops": it.Ops}, nil)
	}
	s.seq.snapFrames = func(reason string, _ []Item) []crp.Frame {
		f := crp.NewFrame(crp.SNAP, crp.Obj{"st": "sess", "ep": r.Ep, "seq": r.Last(), "from": r.Last() + 1,
			"reason": reason, "sessions": s.tableObj()}, nil)
		if b, err := crp.Canon(f.Header); err != nil || len(b) > SessSnapMax {
			return nil // no connection can take it: the subscriber is refused (review N-9)
		}
		return []crp.Frame{f}
	}
	s.seq.refused = func(c daemon.Conn) { c.Send(sessRefusedFrame()) }
	s.hb.Store(time.Now().UnixNano())
	return s, nil
}

// tableObj renders the table sorted by name. Lock order everywhere: seq.mu, then s.mu.
func (s *sessProvider) tableObj() []any {
	s.mu.Lock()
	defer s.mu.Unlock()
	names := make([]string, 0, len(s.table))
	for n := range s.table {
		names = append(names, n)
	}
	sort.Strings(names)
	out := make([]any, 0, len(names))
	for _, n := range names {
		out = append(out, s.table[n].obj())
	}
	return out
}

func (s *sessProvider) Name() string    { return "sess" }
func (s *sessProvider) Feats() []string { return []string{"sess"} }
func (s *sessProvider) Info() (crp.Obj, bool) {
	return s.seq.info(), true
}

// sessRefused is the refusal of a sess subscription whose SNAP would not fit (review N-9): the server answers
// ERR{E_OUTPUT, re:"SUB", st:"sess", msg} and keeps the connection.
func sessRefused() *daemon.SubRefused {
	return &daemon.SubRefused{Code: crp.EOutput, Msg: sessRefusedMsg}
}

// sessRefusedFrame is the same ERR for a subscriber the provider refuses on its own (the first table of a waiting
// subscriber, a SNAP after tmux-restart or overflow): the header the server builds from sessRefused.
func sessRefusedFrame() crp.Frame {
	return crp.NewFrame(crp.ERR, crp.Obj{"code": crp.EOutput, "re": "SUB", "st": "sess", "msg": sessRefusedMsg}, nil)
}

// Sub answers at once when a table is known; otherwise the subscriber waits for the first successful read
// (a failed read sends nothing, spec §4.5). A table whose SNAP is over SessSnapMax refuses the subscription.
func (s *sessProvider) Sub(c daemon.Conn, h crp.Obj) (string, error) {
	p := posOf(c, "sess", h)
	s.mu.Lock()
	known := s.known
	if !known {
		s.waiting[c.ID()] = waitSub{c, p}
	}
	s.mu.Unlock()
	select {
	case s.kick <- struct{}{}:
	default:
	}
	if !known {
		// the first successful read answers with SNAP (poll), so a resume position gets "snapshot" now (review K-F11)
		if p != nil {
			return "snapshot", nil
		}
		return "", nil
	}
	r, ok := s.seq.subscribe(c, p)
	if !ok {
		return "", sessRefused()
	}
	return r, nil
}

func (s *sessProvider) drop(c daemon.Conn) {
	s.mu.Lock()
	delete(s.waiting, c.ID())
	s.mu.Unlock()
	s.seq.unsubscribe(c)
}

func (s *sessProvider) Unsub(c daemon.Conn, _ crp.Obj)     { s.drop(c) }
func (s *sessProvider) Gone(c daemon.Conn)                 { s.drop(c) }
func (s *sessProvider) Ack(c daemon.Conn, a crp.Obj) error { return s.seq.ack(c, a) }
func (s *sessProvider) SetOff(off bool)                    { s.off.Store(off) }
func (s *sessProvider) Heartbeat() time.Time               { return time.Unix(0, s.hb.Load()) }
func (s *sessProvider) Stats(add func(k, v string)) {
	if pid, ok := s.TmuxPid(); ok {
		add("tmux_pid", strconv.FormatInt(pid, 10))
	} else {
		add("tmux_pid", "none")
	}
}

// TmuxPid is WELCOME.host.tmuxPid: the server pid of the last good poll.
func (s *sessProvider) TmuxPid() (int64, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.id.pid, s.pidOK
}

func (s *sessProvider) wanted() bool {
	s.mu.Lock()
	w := len(s.waiting) > 0
	s.mu.Unlock()
	return w || s.seq.count() > 0
}

func (s *sessProvider) Start(stop <-chan struct{}) {
	t := time.NewTicker(s.every)
	defer t.Stop()
	for {
		s.hb.Store(time.Now().UnixNano())
		if !s.off.Load() && s.wanted() {
			s.poll()
		}
		select {
		case <-stop:
			return
		case <-t.C:
		case <-s.kick:
		}
	}
}

// read takes the table through the guard and the gate; any failure returns ok=false and nothing is sent.
func (s *sessProvider) read() (map[string]Row, identity, bool) {
	inode, err := tmuxgate.Guard(s.p.TmuxSock)
	if err != nil {
		return nil, identity{}, false
	}
	// ':' separates the fields. Every field of both listings is tmux's own: tmux never allows ':' or a control
	// character in a session name (it turns ':' into '_' and escapes the rest), and the other fields are numbers and
	// flags. The pane command, which a pane process writes itself (argv[0], anything but NUL), is not in the listing:
	// it is read from /proc (paneCmd, review R-2), so no pane can print a record. Every record still starts with a
	// nonce of this poll and a line without it continues the record before (review A-F5).
	nonce := newNonce()
	ls, err := s.gate.Run("list-sessions", "-F", nonce+":#{pid}:#{session_created}:#{session_attached}:#{session_name}")
	if err != nil {
		s.logFail("list-sessions", err)
		return nil, identity{}, false
	}
	lp, err := s.gate.Run("list-panes", "-a", "-F", nonce+":#{window_active}:#{pane_active}:#{pane_id}:#{pane_pid}:#{pane_dead}:#{session_name}")
	if err != nil {
		s.logFail("list-panes", err)
		return nil, identity{}, false
	}
	rows := map[string]Row{}
	var pid int64
	long := 0
	for _, l := range records(ls, nonce) {
		f := strings.SplitN(l, ":", 4)
		if len(f) != 4 {
			continue
		}
		pid, _ = strconv.ParseInt(f[0], 10, 64)
		if len(validName(f[3])) > MaxRowField {
			long++ // never cut: left out (review N-7)
			continue
		}
		cr, _ := strconv.ParseInt(f[1], 10, 64)
		at, _ := strconv.ParseInt(f[2], 10, 64)
		rows[f[3]] = Row{Name: f[3], Created: cr, Clients: at}
	}
	// The active pane of the active window stands for the session (dodatek A6). tmux lists a pane once per session
	// that holds its window, so a session group shows the same pane_id under each name: a record is the pair
	// (session, pane_id) and every session of a group gets its row (review R-2 f1). tmux prints exactly one active
	// record per session; should a listing ever hold more, the first one counts.
	seen := map[string]bool{}
	for _, l := range records(lp, nonce) {
		f := strings.SplitN(l, ":", 6)
		if len(f) != 6 || f[0] != "1" || f[1] != "1" || seen[f[5]] {
			continue
		}
		r, ok := rows[f[5]]
		if !ok {
			continue
		}
		seen[f[5]] = true
		r.PanePid, _ = strconv.ParseInt(f[3], 10, 64)
		r.Dead = f[4] == "1"
		if !r.Dead { // a dead pane's pid may belong to another process by now
			r.Cmd = s.cmdFn(r.PanePid)
		}
		rows[f[5]] = r
	}
	if long != s.long {
		s.log.Log("sess-name-too-long", "sessions", long, "max", MaxRowField, "why", "sess name too long")
		s.long = long
	}
	s.mu.Lock()
	for n := range rows {
		if !seen[n] {
			// created or killed between the two calls: keep the previous row, or wait for the next poll
			if old, ok := s.table[n]; ok {
				rows[n] = old
			} else {
				delete(rows, n)
			}
		}
	}
	s.mu.Unlock()
	// A server that ended meanwhile has no start time (and no pid when nothing was listed): its table must not go out as
	// that of another server.
	start := tmuxgate.StartTime(pid)
	if start == "" {
		return nil, identity{}, false
	}
	return rows, identity{inode: inode, pid: pid, start: start}, true
}

// paneCmd is the pane's current command the way tmux makes pane_current_command (osdep-linux.c osdep_get_name and
// names.c parse_window_name), read from /proc instead of the listing (review R-2): the foreground process group
// of the pane's terminal (tpgid in /proc/<pane_pid>/stat), argv[0] of its leader up to the first NUL, then
// parseWindowName; cut to MaxRowField at a UTF-8 boundary. "" when the pane has no foreground group or the process is
// gone (tmux shows its default-shell then).
func paneCmd(panePid int64) string {
	if panePid <= 0 {
		return ""
	}
	st, err := os.ReadFile("/proc/" + strconv.FormatInt(panePid, 10) + "/stat")
	if err != nil {
		return ""
	}
	i := bytes.LastIndexByte(st, ')')
	if i < 0 {
		return ""
	}
	// after "pid (comm)": state ppid pgrp session tty_nr tpgid …
	f := strings.Fields(string(st[i+1:]))
	if len(f) < 6 {
		return ""
	}
	tpgid, err := strconv.ParseInt(f[5], 10, 64)
	if err != nil || tpgid <= 0 {
		return ""
	}
	cf, err := os.Open("/proc/" + strconv.FormatInt(tpgid, 10) + "/cmdline")
	if err != nil {
		return ""
	}
	defer cf.Close()
	b, _ := io.ReadAll(io.LimitReader(cf, maxArgv+1))
	if j := bytes.IndexByte(b, 0); j >= 0 {
		b = b[:j]
	}
	return daemon.TruncUTF8(parseWindowName(string(b)), MaxRowField)
}

// parseWindowName is tmux's names.c parse_window_name: drop a leading '"' and everything from the next '"', a
// leading "exec ", leading spaces and dashes, everything from the first space, trailing bytes that are neither
// ASCII alphanumerics nor punctuation; the basename of a name that starts with '/'.
func parseWindowName(in string) string {
	name := strings.TrimPrefix(in, `"`)
	if i := strings.IndexByte(name, '"'); i >= 0 {
		name = name[:i]
	}
	name = strings.TrimPrefix(name, "exec ")
	name = strings.TrimLeft(name, " -")
	if i := strings.IndexByte(name, ' '); i >= 0 {
		name = name[:i]
	}
	for len(name) > 1 && !alnumOrPunct(name[len(name)-1]) {
		name = name[:len(name)-1]
	}
	if strings.HasPrefix(name, "/") {
		name = filepath.Base(name)
	}
	return name
}

// alnumOrPunct is isalnum || ispunct of the C locale.
func alnumOrPunct(c byte) bool {
	return c > ' ' && c < 0x7f
}

// records splits tmux format output into records that start with "<nonce>:" (the prefix removed); a line without the
// prefix is appended, with its newline, to the record before it.
func records(out []byte, nonce string) []string {
	var recs []string
	pre := nonce + ":"
	for _, l := range strings.Split(strings.TrimSuffix(string(out), "\n"), "\n") {
		if rest, ok := strings.CutPrefix(l, pre); ok {
			recs = append(recs, rest)
		} else if len(recs) > 0 {
			recs[len(recs)-1] += "\n" + l
		}
	}
	return recs
}

func newNonce() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// logFail logs a failed read once per streak (verb, exit status; tmux's stderr is not logged: it may name sessions).
func (s *sessProvider) logFail(verb string, err error) {
	if s.failing.Swap(true) {
		return
	}
	s.log.Log("sess-read-failed", "verb", verb, "err", err)
}

func (s *sessProvider) poll() {
	rows, id, ok := s.readFn()
	if !ok {
		s.mu.Lock()
		s.pidOK = false
		s.mu.Unlock()
		return
	}
	s.failing.Store(false)
	// The table change and its seq are one step under seq.mu, so a SNAP never pairs a table with another seq.
	s.seq.mu.Lock()
	s.mu.Lock()
	first := !s.known
	changed := s.known && id != s.id
	s.id, s.pidOK = id, true
	var ops []any
	if first || changed {
		s.table, s.known, s.held = rows, true, nil
	} else {
		ops = s.diff(rows)
	}
	waiting := s.waiting
	s.waiting = map[string]waitSub{}
	s.mu.Unlock()
	switch {
	case changed:
		// spec §4.5: a new server is SNAP{tmux-restart} with the new table, never a del per row
		s.seq.ring.Clear("tmux-restart")
		for id, sub := range s.seq.subs {
			if !s.seq.snapshot(sub, "tmux-restart", nil) {
				delete(s.seq.subs, id) // the table no longer fits a SNAP: ERR, an implicit UNSUB (review N-9)
				s.seq.refused(sub.c)
			}
		}
		s.log.Log("tmux-restart", "pid", id.pid)
	case len(ops) > 0:
		for _, part := range splitOps(s.seq.ring, ops) {
			s.seq.appendLocked("sess", nil, part)
		}
	}
	s.seq.mu.Unlock()
	for _, w := range waiting {
		// a waiting subscriber was told "snapshot" (or nothing): it gets SNAP whatever its position (review K-F11)
		p := w.p
		if p != nil && p.Ep == s.seq.ring.Ep {
			p = nil
		}
		if _, ok := s.seq.subscribe(w.c, p); !ok {
			w.c.Send(sessRefusedFrame())
		}
	}
}

// splitOps cuts the ops of one poll into parts whose EV header stays within SessEvMax (review N-9): each part is an
// item of its own (its own seq). One op is at most a row (name and cmd of 256 B, escaped), far below the limit.
func splitOps(r *Ring, ops []any) [][]any {
	// the header without ops, with the largest seq this poll can reach (its digits count)
	base, err := crp.Canon(crp.Obj{"st": "sess", "ep": r.Ep, "seq": r.Last() + int64(len(ops)), "ops": []any{}})
	if err != nil {
		return [][]any{ops}
	}
	var parts [][]any
	var cur []any
	size := len(base)
	for _, op := range ops {
		b, err := crp.Canon(op)
		n := len(b) + 1 // the comma
		if err != nil {
			n = SessEvMax
		}
		if len(cur) > 0 && size+n > SessEvMax {
			parts = append(parts, cur)
			cur, size = nil, len(base)
		}
		cur = append(cur, op)
		size += n
	}
	return append(parts, cur)
}

// diff applies rows to the table and returns the ops. More than half of the rows vanishing at once is held one
// poll and sent only when the next read confirms it (spec §4.5 mass-drop hold).
func (s *sessProvider) diff(rows map[string]Row) []any {
	var gone []string
	for n := range s.table {
		if _, ok := rows[n]; !ok {
			gone = append(gone, n)
		}
	}
	if len(s.table) > 0 && 2*len(gone) > len(s.table) {
		confirmed := len(s.held) > 0
		for n := range s.held {
			if _, back := rows[n]; back {
				confirmed = false
			}
		}
		if confirmed {
			s.held = nil
		} else {
			s.held = map[string]bool{}
			for _, n := range gone {
				s.held[n] = true
				rows[n] = s.table[n] // keep the vanished rows for this poll
			}
			gone = nil
		}
	} else {
		s.held = nil
	}
	var puts []string
	for n, r := range rows {
		if old, ok := s.table[n]; !ok || old != r {
			puts = append(puts, n)
		}
	}
	sort.Strings(puts)
	sort.Strings(gone)
	var ops []any
	for _, n := range puts {
		ops = append(ops, crp.Obj{"op": "put", "row": rows[n].obj()})
	}
	for _, n := range gone {
		ops = append(ops, crp.Obj{"op": "del", "name": validName(n)})
	}
	s.table = rows
	return ops
}
