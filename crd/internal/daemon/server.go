package daemon

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

// Handshake timeouts on the daemon side (dodatek A3): prelude within 5 s of accept, HELLO within 10 s of it.
const (
	PreludeTimeout = 5 * time.Second
	HelloTimeout   = 10 * time.Second
	preludeMax     = 16 << 10
	healthyWithin  = 10 * time.Second // watchdog: every heartbeat younger than this (spec §7.2)
	// R-3: handshakes have slots of their own; when they are full, the oldest one that has had HandshakeGuard is
	// closed for the newcomer (a slow but honest client gets that long; the 5/10 s prelude/HELLO timeouts stay).
	MaxHandshakes  = 16
	HandshakeGuard = 3 * time.Second
	// MaxConnsPerDev bounds the registered connections of one dev (links other than the one being superseded).
	MaxConnsPerDev = 4
)

// Server is one `crd serve`.
type Server struct {
	P          Paths
	Log        *Logger
	minIdle    time.Duration
	statsEvery time.Duration
	writeTO    time.Duration

	ln      *net.UnixListener
	lockF   *os.File
	table   *ConnTable
	streams []Stream
	byName  map[string]Stream
	rpc     RPCHandler   // nil when package rpc is not linked in
	input   InputHandler // nil when package input is not linked in
	term    TermHandler  // nil when package term is not linked in
	feats   []string
	ep      string
	inGen   string
	host    Host
	started time.Time
	nconn   atomic.Int64
	hbAcc   atomic.Int64
	qTotal  atomic.Int64 // bytes in all writer queues (review N-2)
	shedMu  sync.Mutex

	mu       sync.Mutex
	conns    map[string]*conn
	hs       map[*net.UnixConn]time.Time // connections still in the handshake, with their accept time
	hsWG     sync.WaitGroup
	off      bool
	termOff  bool // crd-term.off
	stopping bool
	stop     chan struct{}
	stopOnce sync.Once
	busyMu   sync.Mutex
	busyAt   []time.Time // E_BUSY refusals within BusyWindow (S-5)
	freeing  atomic.Bool // a FreeOSMemory after a host shed is running (R-6)

	net     *netin.Server // the network entry (net.go); netStop ends it
	netStop func()
}

// notifyStop routes SIGTERM/SIGINT to Serve's stop channel (a test seam: an in-process Serve is stopped through the
// channel, never by a signal to the test process).
var notifyStop = func(c chan<- os.Signal) { signal.Notify(c, syscall.SIGTERM, syscall.SIGINT) }

// Serve runs the daemon until SIGTERM/SIGINT. It returns the exit code.
func Serve(p Paths, stderr io.Writer) int {
	// SIGTERM during seeding is a graceful stop too, not the default exit (review K-F12).
	sig := make(chan os.Signal, 2)
	notifyStop(sig)
	syscall.Umask(0o077)
	// spec §6.3: TMUX/TMUX_PANE would override the socket choice of every tmux child.
	os.Unsetenv("TMUX")
	os.Unsetenv("TMUX_PANE")
	// ~/.claude-remote is the app's live directory: created if missing, its mode left alone; 0700 only on crd's own
	// subtree (spec §7.4, review K-F7).
	if err := os.MkdirAll(p.CR, 0o700); err != nil {
		fmt.Fprintln(stderr, "crd:", err)
		return 1
	}
	for _, d := range []string{p.CRDir, p.State, p.Run} {
		if err := mkdirPrivate(d); err != nil {
			fmt.Fprintln(stderr, "crd:", err)
			return 1
		}
	}
	lg, err := OpenLogBeneath(p)
	if err != nil {
		fmt.Fprintln(stderr, "crd: log:", err)
		return 1
	}
	defer lg.Close()
	if p.Test {
		lg.under = p.UnderRoot
	}
	lockF, err := lockBeneath(p)
	if err != nil {
		lg.Log("second-instance", "lock", p.Lock, "test", p.Test, "pid", os.Getpid())
		return 0
	}
	defer lockF.Close()
	if lim := memoryLimit(p, os.Getenv); lim > 0 {
		debug.SetMemoryLimit(lim) // R-6: the GC works to stay under it before the unit's MemoryMax kills the daemon
	}
	s := &Server{P: p, Log: lg, lockF: lockF, table: NewConnTable(), conns: map[string]*conn{}, hs: map[*net.UnixConn]time.Time{},
		byName: map[string]Stream{}, stop: make(chan struct{}), started: time.Now(), minIdle: IdleFloor,
		statsEvery: 60 * time.Second, writeTO: WriteTimeout}
	if p.Test {
		if ms, err := strconv.Atoi(os.Getenv("CRD_TEST_MIN_IDLE_MS")); err == nil && ms > 0 {
			s.minIdle = time.Duration(ms) * time.Millisecond
		}
		if ms, err := strconv.Atoi(os.Getenv("CRD_TEST_STATS_MS")); err == nil && ms > 0 {
			s.statsEvery = time.Duration(ms) * time.Millisecond
		}
		if ms, err := strconv.Atoi(os.Getenv("CRD_TEST_WRITE_MS")); err == nil && ms > 0 {
			s.writeTO = time.Duration(ms) * time.Millisecond
		}
	} else {
		for _, name := range ignoredEnv(os.Environ()) {
			lg.Log("ignored-env", "name", name)
		}
	}
	s.ep, s.inGen = randHex(8), randHex(8)
	s.host.ID, s.host.Boot = hostFacts()
	env := &Env{Paths: p, Log: lg, Now: time.Now, Ep: s.ep}
	if env.BulkCap, err = bulkCap(os.Getenv); err != nil {
		lg.Log("bulk-cap-refused", "name", BulkCapEnv, "why", err)
	} else if env.BulkCap > 0 {
		lg.Log("bulk-cap", "kb", env.BulkCap>>10)
	}
	for _, f := range factories {
		st, err := f(env)
		if err != nil {
			lg.Log("stream-init-failed", "err", err)
			return 1
		}
		s.streams = append(s.streams, st)
		s.byName[st.Name()] = st
	}
	if rpcFactory != nil {
		// a failed rpc start (the login shell fail-closed, kontrakt R0) costs rpc.exec only: the daemon serves its
		// streams without it, the WELCOME does not offer it and the clients stay on the exec channel
		if h, err := rpcFactory(&RPCEnv{Paths: p, Log: lg, User: passwdUser(), TmuxPid: s.tmuxPid}); err != nil {
			lg.Log("CRITICAL", "rpc-init-failed", TruncUTF8(err.Error(), 200))
		} else {
			s.rpc = h
		}
	}
	if inputFactory != nil {
		if h, err := inputFactory(&InputEnv{Paths: p, Log: lg}); err != nil {
			lg.Log("CRITICAL", "input-init-failed", TruncUTF8(err.Error(), 200)) // like rpc: the feature is not offered
		} else {
			s.input = h
		}
	}
	if termFactory != nil {
		if h, err := termFactory(&TermEnv{Paths: p, Log: lg}); err != nil {
			lg.Log("CRITICAL", "term-init-failed", TruncUTF8(err.Error(), 200)) // like rpc: the feature is not offered
		} else {
			s.term = h
		}
	}
	s.feats = offeredAll(s.streams, s.rpc != nil, s.input != nil, s.term != nil)
	if s.ln, err = listen(p.Sock); err != nil {
		lg.Log("listen-failed", "err", err)
		return 1
	}
	s.hbAcc.Store(time.Now().UnixNano())
	// crd.off present at start: the providers start stopped (no rotation, no polling) before their first round
	if _, err := os.Stat(p.Off); err == nil {
		s.setOff(true)
	}
	if _, err := os.Stat(p.TermOff); err == nil {
		s.setTermOff(true)
	}
	for _, st := range s.streams {
		go st.Start(s.stop)
	}
	if s.input != nil {
		go s.input.Start()
	}
	go s.watchOff()
	go s.acceptLoop()
	s.startNet()
	go s.statsLoop()
	go s.watchdog()
	lg.Log("start", "ep", s.ep, "feats", strings.Join(s.feats, ","), "test", p.Test, "pid", os.Getpid())
	_ = sdNotify("READY=1")
	<-sig
	s.shutdown()
	return 0
}

// shutdown is the graceful stop of spec §7.2: stop accepting, end the input plans and the rpc children, BYE E_SHUTDOWN
// on every connection, flush, exit. A connection still in its handshake is woken (read deadline now) and answers
// E_SHUTDOWN itself (review A-F13).
func (s *Server) shutdown() {
	s.mu.Lock()
	s.stopping = true
	conns := make([]*conn, 0, len(s.conns))
	for _, c := range s.conns {
		conns = append(conns, c)
	}
	for nc := range s.hs {
		_ = nc.SetReadDeadline(time.Now())
	}
	s.mu.Unlock()
	_ = sdNotify("STOPPING=1")
	s.ln.Close()
	s.stopWork(crp.EShutdown, conns)
	bye := ShutdownBye()
	for _, c := range conns {
		c.terminate(&bye, "shutdown")
	}
	deadline := make(chan struct{}) // closed, not a timer's one value: every connection that hangs meets the same end
	time.AfterFunc(2*time.Second, func() { close(deadline) })
	hsDone := make(chan struct{})
	go func() { s.hsWG.Wait(); close(hsDone) }()
	for _, c := range conns {
		select {
		case <-c.wdone:
		case <-deadline:
		}
	}
	select {
	case <-hsDone:
	case <-deadline:
	}
	s.stopNet(conns) // only now: the end of the entry kills its connections, and with them a BYE still on its way
	s.stopOnce.Do(func() { close(s.stop) })
	s.Log.Log("stop", "conns", len(conns))
}

func (s *Server) acceptLoop() {
	for {
		s.hbAcc.Store(time.Now().UnixNano())
		_ = s.ln.SetDeadline(time.Now().Add(time.Second))
		c, err := s.ln.AcceptUnix()
		if err != nil {
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			s.mu.Lock()
			stopping := s.stopping
			s.mu.Unlock()
			if stopping {
				return
			}
			s.Log.Log("accept-error", "err", err)
			time.Sleep(100 * time.Millisecond)
			continue
		}
		go s.handle(c)
	}
}

// Healthy is the watchdog condition: the accept loop and every provider heartbeat are younger than 10 s.
func (s *Server) Healthy() bool {
	now := time.Now()
	if now.Sub(time.Unix(0, s.hbAcc.Load())) > healthyWithin {
		return false
	}
	for _, st := range s.streams {
		if now.Sub(st.Heartbeat()) > healthyWithin {
			return false
		}
	}
	if s.rpc != nil && now.Sub(s.rpc.Heartbeat()) > healthyWithin {
		return false
	}
	if s.term != nil && now.Sub(s.term.Heartbeat()) > healthyWithin {
		return false
	}
	return true
}

// tmuxPid is host.tmuxPid now, from the provider that knows it.
func (s *Server) tmuxPid() (int64, bool) {
	for _, st := range s.streams {
		if tp, ok := st.(TmuxPider); ok {
			return tp.TmuxPid()
		}
	}
	return 0, false
}

// offeredAll is offered plus rpc.exec with rpc.cmd, in.once and term.pty with term.see when their handlers are linked in, in ProductFeats order.
func offeredAll(ss []Stream, rpc, input, term bool) []string {
	have := map[string]bool{"rpc.exec": rpc, crp.FeatRpcCmd: rpc, crp.FeatInOnce: input, crp.FeatTermPty: term, crp.FeatTermSee: term}
	for _, f := range offered(ss) {
		have[f] = true
	}
	var out []string
	for _, f := range ProductFeats {
		if have[f] {
			out = append(out, f)
		}
	}
	return out
}

func (s *Server) watchdog() {
	iv := watchdogInterval()
	if iv <= 0 {
		return
	}
	t := time.NewTicker(iv)
	defer t.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-t.C:
			if s.Healthy() {
				_ = sdNotify("WATCHDOG=1")
			}
		}
	}
}

// watchOff follows crd.off (spec §1.4) and crd-term.off: inotify on ~/.claude-remote plus a 1 s stat backstop.
func (s *Server) watchOff() {
	kick := make(chan struct{}, 1)
	if in, err := NewInotify(); err == nil {
		defer in.Close()
		_ = in.AddDir(s.P.CR)
		go in.Run(func(_, name string) {
			if name == "crd.off" || name == "crd-term.off" || name == "" {
				select {
				case kick <- struct{}{}:
				default:
				}
			}
		})
	}
	t := time.NewTicker(offPoll)
	defer t.Stop()
	for {
		_, err := os.Stat(s.P.Off)
		s.setOff(err == nil)
		_, err = os.Stat(s.P.TermOff)
		s.setTermOff(err == nil)
		select {
		case <-s.stop:
			return
		case <-kick:
		case <-t.C:
		}
	}
}

// setTermOff switches the terminal alone (crd-term.off): its gens end with E_OFF, the connections live on.
func (s *Server) setTermOff(off bool) {
	s.mu.Lock()
	same, busy := s.termOff == off, s.off || s.stopping
	s.termOff = off
	s.mu.Unlock()
	if same || s.term == nil {
		return
	}
	s.Log.Log("crd-term-off", "on", off)
	if off {
		s.term.Refuse(crp.EOff)
	} else if !busy { // else setOff resumes it, or nobody
		s.term.Resume()
	}
}

func (s *Server) setOff(off bool) {
	s.mu.Lock()
	if s.off == off {
		s.mu.Unlock()
		return
	}
	s.off = off
	termOff := s.termOff
	conns := make([]*conn, 0, len(s.conns))
	for _, c := range s.conns {
		conns = append(conns, c)
	}
	s.mu.Unlock()
	s.Log.Log("crd-off", "on", off, "conns", len(conns))
	if off && s.input != nil {
		s.input.Refuse(crp.EOff) // before the wait for the providers: no message starts after crd.off
	}
	if off && s.term != nil {
		s.term.Refuse(crp.EOff)
	}
	// The providers first, so a round already reading ends before a client hears E_OFF (review A-F3); but never more
	// than offWait: a provider that hangs must not keep the BYE, or the way back when crd.off goes away, from
	// happening (review R-1). Each provider in its own goroutine, so one that hangs does not hold up the others.
	var wg sync.WaitGroup
	for _, st := range s.streams {
		wg.Add(1)
		go func() { defer wg.Done(); st.SetOff(off) }()
	}
	all := make(chan struct{})
	go func() { wg.Wait(); close(all) }()
	select {
	case <-all:
	case <-time.After(offWait):
		s.Log.Log("crd-off-slow", "on", off, "waited_ms", offWait.Milliseconds())
	}
	if off {
		s.stopWork(crp.EOff, conns)
		bye := Bye(crp.EOff, MsgOff)
		for _, c := range conns {
			c.terminate(&bye, "off")
			c.origin.killSoon()
		}
		return
	}
	if s.rpc != nil {
		s.rpc.Resume()
	}
	if s.input != nil {
		s.input.Resume()
	}
	if s.term != nil && !termOff {
		s.term.Resume()
	}
}

// ackFlush bounds the wait for the INACKs and TINACKs of the last inputs to be written (B6 R6).
const ackFlush = 500 * time.Millisecond

// stopWork ends what runs for the clients before their BYE: the rpc children (TERM, 1 s, KILL; dodatek 1 A6) and, at
// the same time, the input and the terminal: what has not started is refused with code, a running plan ends within 3 s.
// A BYE drops what is still queued, so the INACKs and TINACKs go out first: a message that arrived must not end as "may have arrived" (K8).
func (s *Server) stopWork(code string, conns []*conn) {
	var wg sync.WaitGroup
	if s.rpc != nil {
		wg.Add(1)
		go func() { defer wg.Done(); s.rpc.Stop() }()
	}
	if s.term != nil {
		wg.Add(1)
		go func() { defer wg.Done(); s.term.Stop(code) }()
	}
	if s.input != nil {
		s.input.Stop(code)
	}
	wg.Wait()
	if s.input == nil && s.term == nil {
		return
	}
	until := time.Now().Add(ackFlush)
	for _, c := range conns {
		if c.feats[crp.FeatInOnce] || c.feats[crp.FeatTermPty] {
			c.w.waitFirstClass(until)
		}
	}
}

// Off reports the crd.off state (stats, tests).
func (s *Server) Off() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.off
}

func (s *Server) statsLoop() {
	t := time.NewTicker(s.statsEvery)
	defer t.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-t.C:
			s.Log.Line(s.StatsLine())
		}
	}
}

// StatsLine is `crd stats …` with the fields crd has, in spec order (§7.6); attach fields are left out.
func (s *Server) StatsLine() string {
	s.mu.Lock()
	n := len(s.conns)
	s.mu.Unlock()
	vals := map[string]string{}
	for _, st := range s.streams {
		st.Stats(func(k, v string) { vals[k] = v })
	}
	var b strings.Builder
	fmt.Fprintf(&b, "crd stats conns=%d devs=%d", n, s.table.Devs())
	if s.rpc != nil {
		s.rpc.Stats(func(k, v string) { vals[k] = v })
	}
	if s.input != nil {
		s.input.Stats(func(k, v string) { vals[k] = v })
	}
	for _, k := range []string{"ev_seq", "ring_bytes", "ev_dropped", "tx_watches", "tmux_pid", "rpc", "rpc_p50_ms",
		"rpc_p90_ms", "denied", "pids", "orphans", "in_applied", "in_refused", "in_unknown"} {
		if v, ok := vals[k]; ok {
			fmt.Fprintf(&b, " %s=%s", k, v)
		}
	}
	if s.term != nil {
		s.term.Stats(func(k, v string) { fmt.Fprintf(&b, " %s=%s", k, v) })
	}
	s.netStats(&b)
	fmt.Fprintf(&b, " rss_kb=%d mem_limit_kb=%d up_s=%d", rssKB(), memLimitKB(), int64(time.Since(s.started).Seconds()))
	return b.String()
}

// encodeBye encodes a handshake-time frame the daemon builds; nil when it cannot (never a panic).
func encodeBye(f crp.Frame) []byte {
	b, err := crp.Encode(f)
	if err != nil {
		return nil
	}
	return b
}

// writeRaw answers a connection that never got a writer: magic + one frame, then close.
func writeRaw(c net.Conn, f crp.Frame) {
	_ = c.SetWriteDeadline(time.Now().Add(2 * time.Second))
	_, _ = c.Write(append([]byte(crp.Magic), encodeBye(f)...))
	c.Close()
}

func (s *Server) stoppingNow() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.stopping
}

// endHandshake removes nc from the handshake set once (registration or refusal).
func (s *Server) endHandshake(nc *net.UnixConn, once *bool) {
	if *once {
		return
	}
	*once = true
	s.mu.Lock()
	delete(s.hs, nc)
	s.mu.Unlock()
	s.hsWG.Done()
}

// PanicSite says what a recovered panic was and where: the type of its value, the function, the file and the line, never
// the value, which may hold what the user typed. Called from the deferred function that recovered.
func PanicSite(r any) string {
	pcs := make([]uintptr, 64)
	frames := runtime.CallersFrames(pcs[:runtime.Callers(2, pcs)])
	for panicked := false; ; {
		f, more := frames.Next()
		if panicked && !strings.HasPrefix(f.Function, "runtime.") {
			return fmt.Sprintf("%T at %s %s:%d", r, f.Function, filepath.Base(f.File), f.Line)
		}
		panicked = panicked || f.Function == "runtime.gopanic"
		if !more {
			return fmt.Sprintf("%T", r)
		}
	}
}

func (s *Server) handle(nc *net.UnixConn) {
	defer func() { // converse has its own
		if r := recover(); r != nil {
			s.Log.Log("CRITICAL", "panic", PanicSite(r), "conn", connID(nil))
			nc.Close()
		}
	}()
	uid, err := peerUID(nc)
	if err != nil || uid != os.Getuid() {
		s.Log.Log("peer-refused", "uid", uid)
		nc.Close()
		return
	}
	s.mu.Lock()
	if s.stopping {
		s.mu.Unlock()
		writeRaw(nc, ShutdownBye())
		return
	}
	full := func() bool { return len(s.hs) >= MaxHandshakes || s.unixConns()+len(s.hs) >= MaxConnsHost }
	if full() && len(s.hs) > 0 {
		var oldest *net.UnixConn
		var at time.Time
		for h, t := range s.hs {
			if oldest == nil || t.Before(at) {
				oldest, at = h, t
			}
		}
		if time.Since(at) >= HandshakeGuard {
			delete(s.hs, oldest) // its goroutine fails on the closed socket and ends its handshake (hsWG) itself
			_ = oldest.Close()
			s.Log.Log("hs-evicted", "age_ms", time.Since(at).Milliseconds())
		}
	}
	if full() && s.off {
		s.mu.Unlock()
		writeRaw(nc, Bye(crp.EOff, MsgOff)) // E_OFF before E_BUSY (S-5): the client stops instead of retrying
		return
	}
	if full() {
		n, h := s.unixConns(), len(s.hs)
		s.mu.Unlock()
		s.Log.Log("conn-limit", "conns", n, "hs", h)
		writeRaw(nc, s.busyBye())
		return
	}
	s.hs[nc] = time.Now()
	s.hsWG.Add(1)
	s.mu.Unlock()
	hsDone := false
	defer s.endHandshake(nc, &hsDone)
	_ = nc.SetDeadline(time.Now().Add(PreludeTimeout))
	br := bufio.NewReaderSize(nc, 64<<10)
	penv, err := readPrelude(br)
	if err != nil {
		if s.stoppingNow() {
			writeRaw(nc, ShutdownBye())
			return
		}
		s.Log.Log("prelude-refused", "err", err)
		nc.Close()
		return
	}
	s.converse(nc, br, penv, origin{kill: func() { nc.Close() }}, func() { s.endHandshake(nc, &hsDone) })
}

// converse carries a connection whose peer is known, from the magic to its end; o says where it came from, hsDone is
// called once it is registered. It returns the connection, nil when it ended before it became one.
func (s *Server) converse(nc net.Conn, br *bufio.Reader, penv map[string]string, o origin, hsDone func()) (c *conn) {
	// The general backstop (dodatek 2 P1.1): a panic in this connection's goroutine closes this connection only.
	defer func() {
		if r := recover(); r != nil {
			s.Log.Log("CRITICAL", "panic", PanicSite(r), "conn", connID(c))
			if c != nil {
				s.closeConn(c)
			}
			o.kill()
		}
	}()
	s.mu.Lock()
	off, stopping := s.off, s.stopping
	s.mu.Unlock()
	if off {
		writeRaw(nc, Bye(crp.EOff, MsgOff)) // R8: accept, answer E_OFF, close
		return
	}
	if stopping {
		writeRaw(nc, ShutdownBye())
		return
	}
	if _, err := nc.Write([]byte(crp.Magic)); err != nil {
		nc.Close()
		return
	}
	_ = nc.SetDeadline(time.Now().Add(HelloTimeout))
	fail := func(code, msg string) {
		_, _ = nc.Write(encodeBye(Bye(code, msg)))
		nc.Close()
	}
	failRead := func(err error) {
		var pe *crp.ProtoError
		switch {
		case s.stoppingNow():
			_, _ = nc.Write(encodeBye(ShutdownBye()))
			nc.Close()
		case errors.As(err, &pe):
			fail(pe.Code, pe.Msg)
		default:
			nc.Close()
		}
	}
	if err := crp.ReadMagic(br); err != nil {
		failRead(err)
		return
	}
	rd := crp.NewReader(br, crp.C2S)
	hf, err := rd.Next()
	if err != nil {
		failRead(err)
		return
	}
	neg := Negotiate(hf.Header, ProtoMin, ProtoMax, s.feats, crp.DefaultMaxFrame)
	if !neg.OK {
		_, _ = nc.Write(encodeBye(neg.ByeFrame()))
		nc.Close()
		return
	}
	dev, _ := crp.Str(hf.Header, "dev")
	link, _ := crp.Str(hf.Header, "link")
	att, _ := crp.Int(hf.Header, "att")
	if !ValidKey(dev, link) {
		fail(crp.EProto, "bad dev or link")
		return
	}
	if o.net && dev != o.dev {
		s.Log.Log("conn-dev-refused", "via", "net", "pin", o.pin)
		fail(crp.EProto, "dev is not the one of this key")
		return
	}
	rd.MaxFrame = int(neg.MaxFrame)
	id := fmt.Sprintf("c-%04d", s.nconn.Add(1))
	c = &conn{s: s, nc: nc, origin: o, id: id, dev: dev, link: link, att: att, feats: map[string]bool{}, done: make(chan struct{}),
		wdone: make(chan struct{}), resume: map[string]crp.Obj{}, env: penv}
	for _, f := range neg.Feats {
		c.feats[f] = true
	}
	if pm, ok := crp.Int(hf.Header, "pingMs"); ok && pm > 0 {
		c.pingMs.Store(ClampPingMs(pm))
	}
	if rs, ok := crp.Sub(hf.Header, "resume"); ok {
		for st, v := range rs {
			if o, ok := v.(map[string]any); ok {
				c.resume[st] = o
			}
		}
	}
	if c.feats[crp.FeatTermPty] {
		c.term = NewTermTable(id, s.term, c.Send, time.Now)
	}
	c.w = newWriter(nc, int(neg.MaxFrame), func() { o.end(nc); close(c.wdone) })
	c.w.deadline, c.w.kill, c.w.timeout = nc.SetWriteDeadline, o.kill, s.writeTO
	c.w.host = &s.qTotal
	c.w.failed = func(err error) {
		var ne net.Error
		if errors.As(err, &ne) && ne.Timeout() {
			c.setCause("write-timeout") // the client stopped reading (review N-6), not its EOF
		}
	}
	s.mu.Lock()
	// crd.off or SIGTERM may have come after the check behind the prelude: registration and the check are one step
	// under s.mu, and setOff/shutdown take their snapshot of s.conns under the same lock (review K-F1/A-F3/A-F13).
	if closed(o.done) { // revoked while its HELLO was read: it must not take the place of another connection
		s.mu.Unlock()
		nc.Close()
		return
	}
	if s.off || s.stopping {
		off := s.off
		s.mu.Unlock()
		if off {
			fail(crp.EOff, MsgOff)
		} else {
			_, _ = nc.Write(encodeBye(ShutdownBye()))
			nc.Close()
		}
		return
	}
	// per-dev cap after SUPERSEDED is resolved: a connection on the same (dev, link) is replaced, not counted
	devConns := 0
	for _, o := range s.conns {
		if o.dev == dev && o.link != link && o.origin.net == c.origin.net {
			devConns++
		}
	}
	if devConns >= MaxConnsPerDev {
		s.mu.Unlock()
		s.Log.Log("conn-limit", "dev", dev, "conns", devConns)
		_, _ = nc.Write(encodeBye(s.busyBye()))
		nc.Close()
		return
	}
	res := s.table.Hello(id, dev, link, att)
	if !res.Accept {
		s.mu.Unlock()
		s.Log.Log("conn-stale", "dev", dev, "link", link, "att", att, "live", res.Current)
		fail(crp.Stale, MsgStale)
		return
	}
	old := s.conns[res.Superseded]
	s.conns[id] = c
	s.mu.Unlock()
	hsDone()
	if o.net {
		go s.watchGone(c)
	}
	if old != nil {
		old.supersede()
	}
	// HELLO.resume subscribes the named durable streams at once (vectors 06, 07, 08, 27); their replay or SNAP is
	// queued behind WELCOME, which the writer sends first (it has the highest class and the writer starts after it).
	streams, resumed := crp.Obj{}, crp.Obj{}
	for _, st := range s.streams {
		if !c.feats[st.Name()] {
			continue
		}
		if info, ok := st.Info(); ok {
			streams[st.Name()] = info
		}
	}
	names := make([]string, 0, len(c.resume))
	for st := range c.resume {
		names = append(names, st)
	}
	sort.Strings(names)
	var refused []crp.Frame
	for _, name := range names {
		st := s.byName[name]
		if st == nil || !c.feats[name] {
			continue
		}
		pos := c.resume[name]
		h := crp.Obj{"st": name, "ep": pos["ep"], "seq": pos["seq"]}
		r, err := st.Sub(c, h)
		var sr *SubRefused
		if errors.As(err, &sr) {
			refused = append(refused, subRefusal(name, sr)) // after WELCOME, never in resumed (dodatek A3)
			continue
		}
		if err != nil {
			s.closeConn(c)
			fail(crp.EProto, err.Error())
			c.w.abort() // the writer never ran: what HELLO.resume queued leaves the host's sum
			return
		}
		if r != "" {
			resumed[name] = r
		}
		c.subs.Store(name, true)
	}
	host := s.host
	for _, st := range s.streams {
		if tp, ok := st.(TmuxPider); ok {
			host.TmuxPid, host.HasTmuxP = tp.TmuxPid()
		}
	}
	wh := WelcomeHeader(neg, id, cliSrv(), time.Now().UnixMilli(), host, streams, s.inGen, resumed)
	welcome := crp.NewFrame(crp.WELCOME, wh, nil)
	if b, err := crp.Encode(welcome); err == nil && len(b)-4 > crp.MaxWelcome {
		s.Log.Log("welcome-too-big", "conn", id)
	}
	c.Send(welcome)
	for _, f := range refused {
		c.Send(f) // the same writer class as WELCOME, FIFO within it: behind WELCOME
	}
	c.writing = true
	go c.w.runGuarded(s.Log, id)
	s.Log.Log("conn-open", append([]any{"conn", id, "dev", dev, "link", link, "att", att, "superseded", res.Superseded}, o.logged()...)...)
	c.readLoop(rd)
	s.closeConn(c)
	return
}

// SrvString is WELCOME.srv; set by the cli package (crd version string).
var SrvString = "crd"

func cliSrv() string { return SrvString }

// readPrelude reads `crd-shim 1 {uid, env}`; env is kept per connection for the rpc children (spec §6.4).
func readPrelude(br *bufio.Reader) (map[string]string, error) {
	line, err := br.ReadSlice('\n')
	if err != nil {
		return nil, err
	}
	if len(line) > preludeMax {
		return nil, errors.New("prelude too long")
	}
	rest, ok := strings.CutPrefix(string(line), "crd-shim 1 ")
	if !ok {
		return nil, errors.New("not a crd-shim 1 prelude")
	}
	var p struct {
		UID int               `json:"uid"`
		Env map[string]string `json:"env"`
	}
	if err := json.Unmarshal([]byte(rest), &p); err != nil {
		return nil, err
	}
	if p.UID != os.Getuid() {
		return nil, errors.New("prelude uid differs")
	}
	return p.Env, nil
}

func (s *Server) closeConn(c *conn) {
	c.closeOnce.Do(func() {
		s.mu.Lock()
		if s.conns[c.id] == c {
			delete(s.conns, c.id)
		}
		s.table.Gone(c.id, c.dev, c.link)
		s.mu.Unlock()
		// Done first: a provider that registers c after its Gone sees it closed (sess waiting, review K-F4/A-F12).
		c.closeDone()
		for _, st := range s.streams {
			st.Gone(c)
		}
		if s.rpc != nil {
			s.rpc.Gone(c)
		}
		if s.input != nil {
			s.input.Gone(c)
		}
		if c.term != nil {
			c.term.Close()
		}
		c.w.terminate(nil)
		s.Log.Log("conn-close", append([]any{"conn", c.id, "dev", c.dev, "link", c.link, "att", c.att, "cause", c.cause()}, c.origin.logged()...)...)
	})
}

// conn is one CRP connection.
type conn struct {
	s             *Server
	nc            net.Conn
	origin        origin
	id, dev, link string
	att           int64
	feats         map[string]bool
	resume        map[string]crp.Obj
	env           map[string]string // the shim prelude's environment (spec §6.4)
	w             *writer
	term          *TermTable // nil without term.pty
	pingMs        atomic.Int64
	done, wdone   chan struct{}
	doneOnce      sync.Once // done has two closers: closeConn and, for the network, watchGone
	writing       bool      // the writer was started, so wdone will be closed (converse's goroutine only)
	closeOnce     sync.Once
	subs          sync.Map
	dispatchMu    sync.Mutex
	dead          atomic.Bool
	causeMu       sync.Mutex
	closeCause    string
}

func (c *conn) ID() string            { return c.id }
func (c *conn) Feat(name string) bool { return c.feats[name] }

func connID(c *conn) string {
	if c == nil {
		return "-"
	}
	return c.id
}

// Send queues f (writer.go). A frame this connection cannot carry ends this connection only: BYE E_FRAME when the
// frame is over the negotiated maxFrame or does not encode, a close without BYE when the queue is over its limit.
func (c *conn) Send(f crp.Frame) {
	switch err := c.w.send(f); {
	case err == nil:
		if c.origin.net && c.s.qTotal.Load() > netQueueBudget {
			c.s.shedNet()
		}
		if c.s.qTotal.Load() > hostQueueBudget {
			c.s.shedQueues()
		}
	case errors.Is(err, errOverflow):
		c.s.Log.Log("conn-overflow", "conn", c.id, "type", f.Type.Name())
		c.terminate(nil, "overflow")
	default:
		c.s.Log.Log("frame-refused", "conn", c.id, "type", f.Type.Name(), "err", TruncUTF8(err.Error(), 120))
		c.Fail(crp.EFrame, "frame over maxFrame")
	}
}

// Done of a connection from the network is closed at the latest when the entry gave the connection up: asked here, it
// says the same as the check in front of dispatch, however late watchGone runs.
func (c *conn) Done() <-chan struct{} {
	if closed(c.origin.done) {
		c.closeDone()
	}
	return c.done
}

func (c *conn) closeDone() { c.doneOnce.Do(func() { close(c.done) }) }

func (c *conn) Resume(st string) (string, int64, bool) {
	o, ok := c.resume[st]
	if !ok {
		return "", 0, false
	}
	ep, ok1 := crp.Str(o, "ep")
	seq, ok2 := crp.Int(o, "seq")
	return ep, seq, ok1 && ok2
}

func (c *conn) Fail(code, msg string) {
	bye := Bye(code, msg)
	c.terminate(&bye, code)
}

func (c *conn) terminate(bye *crp.Frame, cause string) {
	c.setCause(cause)
	c.dead.Store(true)
	c.w.terminate(bye)
}

func (c *conn) setCause(cause string) {
	c.causeMu.Lock()
	if c.closeCause == "" {
		c.closeCause = cause
	}
	c.causeMu.Unlock()
}

func (c *conn) cause() string {
	c.causeMu.Lock()
	defer c.causeMu.Unlock()
	if c.closeCause == "" {
		return "eof"
	}
	return c.closeCause
}

// supersede waits for a dispatch in progress; every frame read afterwards is discarded (spec §2.5, vector 24).
func (c *conn) supersede() {
	c.dispatchMu.Lock()
	c.dead.Store(true)
	c.dispatchMu.Unlock()
	bye := Bye(crp.Superseded, MsgSuperseded)
	c.terminate(&bye, "superseded")
	c.origin.killSoon()
}

func (c *conn) readLoop(rd *crp.Reader) {
	for {
		pm := c.pingMs.Load()
		_ = c.nc.SetReadDeadline(time.Now().Add(IdleLimit(pm, c.s.minIdle)))
		f, err := rd.Next()
		if err != nil {
			var pe *crp.ProtoError
			var ne net.Error
			switch {
			case closed(c.origin.done):
				c.lost()
			case errors.As(err, &pe):
				c.Fail(pe.Code, pe.Msg)
			case errors.As(err, &ne) && ne.Timeout():
				c.terminate(nil, "idle")
			default:
				// the client closed its side: what is queued still goes out (a half-closed shim, review K-F9)
				c.setCause("eof")
				c.dead.Store(true)
				c.w.finish()
			}
			return
		}
		c.dispatchMu.Lock()
		if c.dead.Load() || closed(c.origin.done) { // rd holds frames read before a device was revoked
			c.dispatchMu.Unlock()
			if closed(c.origin.done) {
				c.lost() // watchGone may not have run yet: the log says why
			}
			return
		}
		err = c.dispatch(f)
		c.dispatchMu.Unlock()
		if err != nil {
			c.Fail(crp.EProto, err.Error())
			return
		}
	}
}

// termActive implements Env.TermActive.
func (c *conn) termActive() bool { return c.term != nil && c.term.Active() }

// featureOf maps the types whose feature was not negotiated (dodatek R4).
var featureOf = map[crp.Type]string{crp.TSIZE: crp.FeatTermPty, crp.TIN: crp.FeatTermPty, crp.INSKIP: "in", crp.RPC: "rpc.exec"}

func (c *conn) dispatch(f crp.Frame) error {
	if f.Ignored {
		return nil
	}
	if c.term != nil {
		st, _ := crp.Str(f.Header, "st")
		if f.Type == crp.TIN || f.Type == crp.TSIZE || (st == crp.FeatTermPty && (f.Type == crp.SUB || f.Type == crp.UNSUB)) {
			return c.term.Frame(f)
		}
	}
	switch f.Type {
	case crp.PING:
		t, _ := crp.Int(f.Header, "t")
		c.Send(Pong(t, time.Now().UnixMilli()))
	case crp.PONG:
	case crp.STATE:
		if pm, ok := crp.Int(f.Header, "pingMs"); ok && pm > 0 {
			c.pingMs.Store(ClampPingMs(pm))
		}
	case crp.BYE:
		c.terminate(nil, "client-bye")
	case crp.SUB, crp.UNSUB:
		st, _ := crp.Str(f.Header, "st")
		s := c.s.byName[st]
		if s == nil || !c.feats[st] {
			return fmt.Errorf("%s of a stream not offered: %q", f.Type.Name(), st)
		}
		if f.Type == crp.UNSUB {
			s.Unsub(c, f.Header)
			c.subs.Delete(st)
			return nil
		}
		if _, err := s.Sub(c, f.Header); err != nil {
			var sr *SubRefused
			if errors.As(err, &sr) {
				c.Send(subRefusal(st, sr)) // this SUB only: the connection and its other subscriptions live on
				return nil
			}
			return err
		}
		c.subs.Store(st, true)
	case crp.ACK:
		acks, ok := crp.Sub(f.Header, "acks")
		if !ok {
			return errors.New("ACK.acks is not an object")
		}
		for st, v := range acks {
			s := c.s.byName[st]
			a, ok := v.(map[string]any)
			if c.term != nil && st == crp.FeatTermPty && ok {
				if err := c.term.Ack(a); err != nil {
					return err
				}
				continue
			}
			if s == nil || !c.feats[st] || !ok {
				return fmt.Errorf("ACK of a stream not offered: %q", st)
			}
			if err := s.Ack(c, a); err != nil {
				return err
			}
		}
		if tx, ok := f.Header["tx"]; ok {
			m, ok := tx.(map[string]any)
			s := c.s.byName["tx"]
			if !ok || s == nil || !c.feats["tx"] {
				return errors.New("ACK.tx without the tx feature")
			}
			if err := s.Ack(c, m); err != nil {
				return err
			}
		}
	case crp.RPC:
		if c.s.rpc == nil || !c.feats["rpc.exec"] {
			return errors.New("RPC without feature rpc.exec")
		}
		return c.s.rpc.Exec(c, f)
	case crp.IN:
		if c.s.input == nil || !c.feats[crp.FeatInOnce] {
			return errors.New("IN without feature " + crp.FeatInOnce)
		}
		c.s.input.In(c, f)
	case crp.HELLO:
		return errors.New("HELLO after the handshake")
	default:
		if feat, ok := featureOf[f.Type]; ok {
			return fmt.Errorf("%s without feature %s", f.Type.Name(), feat)
		}
		return fmt.Errorf("%s from a client", f.Type.Name())
	}
	return nil
}

// subRefusal is the ERR answering a SUB (or a HELLO.resume entry) that its stream refused.
func subRefusal(st string, sr *SubRefused) crp.Frame {
	h := crp.Obj{}
	for k, v := range sr.Extra {
		h[k] = v
	}
	h["code"], h["re"], h["st"] = sr.Code, "SUB", st
	if sr.Msg != "" {
		h["msg"] = TruncUTF8(sr.Msg, MaxByeMsg)
	}
	return crp.NewFrame(crp.ERR, h, nil)
}

// offWait bounds how long setOff waits for the providers (review R-1); production value pinned by a test (D-3).
var offWait = time.Second

// offPoll is the stat backstop of watchOff next to inotify (a test raises it to tell the two apart, R22).
var offPoll = time.Second

// busyBye is BusyBye with retryMs from the refusals of the last BusyWindow (S-5).
func (s *Server) busyBye() crp.Frame {
	now := time.Now()
	s.busyMu.Lock()
	keep := s.busyAt[:0]
	for _, t := range s.busyAt {
		if now.Sub(t) < BusyWindow {
			keep = append(keep, t)
		}
	}
	if len(keep) < 64 {
		keep = append(keep, now)
	}
	s.busyAt = keep
	n := len(keep)
	s.busyMu.Unlock()
	return BusyBye(BusyRetry(n, rand.Float64()))
}

// hostQueueBudget is MaxHostQueueBytes (a test lowers it).
var hostQueueBudget int64 = MaxHostQueueBytes

// shedQueues closes connections while the sum of all writer queues is over the host's budget (review N-2), the one
// whose queue has stood still the longest first (R-5): a client that reads slowly but steadily keeps its head fresh
// and outlives connections that hold their queue and never read, whatever their sizes. Ties go to the larger queue.
// The closed one sees EOF and resumes from its positions like after its own overflow. After a shed the heap goes
// back to the OS (R-6).
func (s *Server) shedQueues() { s.shed("host", s.qTotal.Load, hostQueueBudget, false) }

// shed is shedQueues for one sum and its budget. netOnly takes only connections from the network, and of them only
// those over their fair share (shedNet): the budget is small, and a slow reader is not to pay for one that does not read.
func (s *Server) shed(scope string, sum func() int64, budget int64, netOnly bool) {
	s.shedMu.Lock()
	defer s.shedMu.Unlock()
	shed := false
	for tries := 0; sum() > budget && tries < MaxConnsHost; tries++ {
		share := budget / max(1, int64(s.netQueues()))
		var pick *conn
		var age time.Duration
		most := 0
		now := time.Now()
		s.mu.Lock()
		for _, c := range s.conns {
			q := c.w.queued()
			if q == 0 || (netOnly && (!c.origin.net || int64(q) <= share)) {
				continue
			}
			a := c.w.stalled(now)
			if pick == nil || a > age || (a == age && q > most) {
				pick, age, most = c, a, q
			}
		}
		s.mu.Unlock()
		if pick == nil {
			break
		}
		s.Log.Log("conn-overflow", "conn", pick.id, "scope", scope, "queued", most, "stalled_ms", age.Milliseconds())
		pick.setCause("overflow-" + scope)
		pick.dead.Store(true)
		pick.w.abort()
		shed = true
	}
	if shed && s.freeing.CompareAndSwap(false, true) {
		go func() { debug.FreeOSMemory(); s.freeing.Store(false) }()
	}
}

// Conns is the number of open connections (tests, stats).
func (s *Server) Conns() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.conns)
}
