package rpc

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// Concurrency limits (dodatek 1 A5, B0:232). 16 per host: TasksMax=256 of the unit (§7.2) minus the daemon's own
// threads (~30) and the B3 attach clients leaves room for 16 shells with a few children each; the §7.7 mix needs
// under 2 at a time per device. 6 per connection keeps one device from taking them all. pids.current over 192
// (75 % of TasksMax) refuses before a fork would.
const (
	maxPerConn   = 6
	maxPerHost   = 16
	maxPerDev    = 10 // of them for all connections of one device
	maxPids      = 192
	maxHeader    = 32 << 10
	maxStdin     = 256 << 10
	maxMs        = 120000
	statWindow   = 256
	heartbeatInt = time.Second
)

type connKey = daemon.RPCConn

// beforeAdmit runs in Exec between the checks and the admission of a job (a test seam for the Stop/Gone race; nil in
// production).
var beforeAdmit func()

// hasFeat reports whether c negotiated name; a connection that cannot tell has not.
func hasFeat(c daemon.RPCConn, name string) bool {
	x, ok := c.(interface{ Feat(string) bool })
	return ok && x.Feat(name)
}

func closed(ch <-chan struct{}) bool {
	select {
	case <-ch:
		return true
	default:
		return false
	}
}

// Handler is the rpc exec side of the daemon (daemon.RPCHandler).
type Handler struct {
	env    *daemon.RPCEnv
	shell  string
	choom  bool
	nonce  string
	boot   string
	cgroup string
	pidsOf func() int // pids.current of crd's cgroup; in test mode unknown (-1): the tests share the session scope

	mu       sync.Mutex
	jobs     map[*job]bool
	byConn   map[connKey]map[int64]*job
	gone     map[connKey]bool
	hostBuf  int64
	stopping bool
	wg       sync.WaitGroup
	total    int64
	denied   int64
	orphans  int
	durs     []int64
	hb       time.Time
}

func init() { daemon.RegisterRPC(New) }

// loginShell is daemon.LoginShell (a test makes it fail).
var loginShell = daemon.LoginShell

// New builds the handler: instance nonce, login shell (fail-closed), start-up reap. The reap runs also when the
// login shell fails: the children an earlier start left behind end although this start offers no rpc.exec.
func New(env *daemon.RPCEnv) (daemon.RPCHandler, error) {
	h := &Handler{env: env, nonce: randNonce(), boot: bootID(), jobs: map[*job]bool{},
		byConn: map[connKey]map[int64]*job{}, gone: map[connKey]bool{}, hb: time.Now()}
	sh, err := loginShell()
	if err != nil {
		h.reap()
		return nil, err
	}
	h.shell = sh
	if st, err := os.Stat(choomPath); err == nil && st.Mode().IsRegular() && st.Mode().Perm()&0o111 != 0 {
		h.choom = true
	}
	h.cgroup, _ = daemon.CgroupOf(0)
	h.pidsOf = func() int { return pidsCurrent(h.cgroup) }
	if env.Paths.Test {
		h.pidsOf = func() int { return -1 }
	}
	h.orphans = h.reap()
	go h.beat()
	return h, nil
}

func randNonce() string {
	b := make([]byte, 8)
	f, err := os.Open("/dev/urandom")
	if err == nil {
		_, err = f.Read(b)
		f.Close()
	}
	if err != nil {
		s := sha256.Sum256([]byte(fmt.Sprint(time.Now().UnixNano(), os.Getpid())))
		copy(b, s[:])
	}
	return hex.EncodeToString(b)
}

// beat is the dispatcher heartbeat for the watchdog (spec §7.2): it takes the handler's lock every second, so a
// stuck dispatcher stops it, and a long ms does not (nothing holds the lock while a child runs).
func (h *Handler) beat() {
	t := time.NewTicker(heartbeatInt)
	defer t.Stop()
	for range t.C {
		h.mu.Lock()
		h.hb = time.Now()
		h.mu.Unlock()
	}
}

// Heartbeat implements daemon.RPCHandler.
func (h *Handler) Heartbeat() time.Time {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.hb
}

// Stats implements daemon.RPCHandler: rpc rpc_p50_ms rpc_p90_ms denied pids orphans.
func (h *Handler) Stats(put func(k, v string)) {
	h.mu.Lock()
	d := append([]int64(nil), h.durs...)
	total, denied, orphans := h.total, h.denied, h.orphans
	h.mu.Unlock()
	put("rpc", fmt.Sprint(total))
	if len(d) > 0 {
		sort.Slice(d, func(a, b int) bool { return d[a] < d[b] })
		put("rpc_p50_ms", fmt.Sprint(d[len(d)*50/100]))
		put("rpc_p90_ms", fmt.Sprint(d[len(d)*90/100]))
	}
	put("denied", fmt.Sprint(denied))
	put("pids", fmt.Sprint(h.pidsOf()))
	put("orphans", fmt.Sprint(orphans))
}

// Exec implements daemon.RPCHandler.
func (h *Handler) Exec(c daemon.RPCConn, f crp.Frame) error {
	id, _ := crp.Int(f.Header, "id")
	m, _ := crp.Str(f.Header, "m")
	tag, _ := crp.Str(f.Header, "tag")
	cmd, _ := crp.Str(f.Header, "cmd")
	ms, _ := crp.Int(f.Header, "ms")
	exp, hasExp := crp.Int(f.Header, "exp") // read for the writes of rpc.cmd only (Refused, Admit)
	h.mu.Lock()
	if h.stopping || h.gone[c] {
		h.mu.Unlock()
		return nil
	}
	if _, dup := h.byConn[c][id]; dup {
		h.mu.Unlock()
		// a running id again: the client broke §6.1 (id unique per connection); E_PROTO like any other header
		// violation of §3.2, the connection ends (its running rpcs with it)
		return fmt.Errorf("RPC id %d already running", id)
	}
	h.mu.Unlock()
	j := &job{c: c, id: id, tag: tag, sum: cmdSum(cmd), ms: ms, kill: make(chan string), start: time.Now()}
	hdr, _ := crp.Canon(f.Header)
	rule := ""
	switch {
	case m != "exec":
		rule = "m:" + m
	case len(hdr) > maxHeader || len(f.Blob) > maxStdin:
		rule = "size"
	case strings.IndexByte(cmd, 0) >= 0:
		rule = "nul"
	default:
		rule = Refused(tag, cmd, len(f.Blob), hasFeat(c, crp.FeatRpcCmd), exp, hasExp, time.Now().UnixMilli())
	}
	if rule != "" {
		h.mu.Lock()
		h.denied++
		h.total++
		h.mu.Unlock()
		h.sendLogged(j, *errFrame(id, crp.EDenied, rule, nil), "denied", rule)
		return nil
	}
	if ms > maxMs {
		h.env.Log.Log("rpc-ms-clipped", "conn", c.ID(), "id", id, "ms", ms)
		ms = maxMs // clipped, not refused: a long probe still runs, bounded (dodatek 1 A5)
	}
	if ms < 1 {
		ms = 1
	}
	j.ms = ms
	if beforeAdmit != nil {
		beforeAdmit()
	}
	h.mu.Lock()
	// again under the lock that admits the job: a Stop or Gone that ran during deny_scan saw no job of this rpc, so
	// it must not start one (it would outlive SIGTERM/crd.off or serve a closed connection). The connection's Done
	// is closed before its Gone runs, so a Gone without running jobs is seen here too.
	if h.stopping || h.gone[c] || closed(c.Done()) {
		h.mu.Unlock()
		return nil
	}
	// the clock is read under the lock: a write that waited for it past its exp starts nothing
	now := time.Now()
	left, code := Admit(tag, ms, exp, now.UnixMilli())
	if code != "" {
		h.total++
		h.mu.Unlock()
		h.sendLogged(j, *errFrame(id, code, "", nil), "expired", "")
		return nil
	}
	if j.limits, _ = RuleOf(tag); j.limits.Exp {
		j.until = now.Add(time.Duration(left) * time.Millisecond)
	}
	busy := len(h.byConn[c]) >= maxPerConn || len(h.jobs) >= maxPerHost || h.ofDev(c.Dev()) >= maxPerDev
	if !busy {
		if n := h.pidsOf(); n > maxPids {
			busy = true
		}
	}
	if busy {
		h.total++
		h.mu.Unlock()
		h.sendLogged(j, *errFrame(id, crp.EBusy, "", nil), "busy", "")
		return nil
	}
	if h.byConn[c] == nil {
		h.byConn[c] = map[int64]*job{}
	}
	h.byConn[c][id] = j
	h.jobs[j] = true
	h.wg.Add(1)
	h.mu.Unlock()
	go h.run(j, cmd, f.Blob, h.childEnv(c, tag))
	return nil
}

// finish frees what j still has: its buffer, held until the answer is out, and its slots if there was none.
func (h *Handler) finish(j *job) {
	h.mu.Lock()
	h.hostBuf -= j.buf
	j.buf = 0
	h.leave(j)
	h.mu.Unlock()
	h.wg.Done()
}

// leave frees the job's slots, of the host and of its connection, and its id there (h.mu held). The final answer does it
// before it is sent, when the child has been reaped: a client that has its RPCRES may send the next one, under the same id
// too, and that must hit neither the limits nor "already running". A newer job under the same id stays.
func (h *Handler) leave(j *job) {
	delete(h.jobs, j)
	if m := h.byConn[j.c]; m != nil && m[j.id] == j {
		delete(m, j.id)
		if len(m) == 0 {
			delete(h.byConn, j.c)
			delete(h.gone, j.c)
		}
	}
}

// Gone implements daemon.RPCHandler: the connection's children end, nothing more is sent to it.
func (h *Handler) Gone(c daemon.RPCConn) {
	h.mu.Lock()
	var js []*job
	for _, j := range h.byConn[c] {
		js = append(js, j)
	}
	if len(js) > 0 {
		h.gone[c] = true
	}
	h.mu.Unlock()
	for _, j := range js {
		j.end("gone")
	}
}

// Stop implements daemon.RPCHandler (SIGTERM, crd.off): every group gets TERM, 1 s, KILL; returns when all are
// reaped, at most 3 s.
func (h *Handler) Stop() {
	h.mu.Lock()
	h.stopping = true
	var js []*job
	for j := range h.jobs {
		js = append(js, j)
	}
	h.mu.Unlock()
	for _, j := range js {
		j.end("stop")
	}
	done := make(chan struct{})
	go func() { h.wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		h.env.Log.Log("rpc-stop-slow", "running", len(js))
	}
}

// Resume implements daemon.RPCHandler (crd.off removed).
func (h *Handler) Resume() {
	h.mu.Lock()
	h.stopping = false
	h.mu.Unlock()
}

// reply sends the result of a started rpc (nil frame = no answer) and logs it.
func (h *Handler) reply(j *job, f *crp.Frame, what string) {
	h.mu.Lock()
	h.total++
	h.durs = append(h.durs, time.Since(j.start).Milliseconds())
	if len(h.durs) > statWindow {
		h.durs = h.durs[len(h.durs)-statWindow:]
	}
	gone := h.gone[j.c]
	h.leave(j)
	h.mu.Unlock()
	if f == nil {
		h.logRPC(j, "-", what)
		return
	}
	h.sendTo(j, *f, gone, what, "")
}

func (h *Handler) replyOK(j *job, rc int64, out []byte) {
	h.mu.Lock()
	h.total++
	h.durs = append(h.durs, time.Since(j.start).Milliseconds())
	if len(h.durs) > statWindow {
		h.durs = h.durs[len(h.durs)-statWindow:]
	}
	gone := h.gone[j.c]
	h.leave(j)
	h.mu.Unlock()
	if !gone {
		for _, f := range ResultFrames(j.id, rc, out, crp.Piece) {
			j.c.Send(f)
		}
	}
	h.logRPC(j, fmt.Sprint(rc), "")
}

func (h *Handler) sendLogged(j *job, f crp.Frame, what, rule string) {
	h.mu.Lock()
	gone := h.gone[j.c]
	h.mu.Unlock()
	h.sendTo(j, f, gone, what, rule)
}

func (h *Handler) sendTo(j *job, f crp.Frame, gone bool, what, rule string) {
	if !gone {
		j.c.Send(f)
	}
	rc := "-"
	if v, ok := crp.Int(f.Header, "rc"); ok {
		rc = fmt.Sprint(v)
	}
	if rule == "" {
		rule = what
	}
	h.logRPC(j, rc, rule)
}

// logRPC is the one log line per rpc: tag, sha-256/8 of cmd, rc, ms, rule — never output (spec §7.6).
func (h *Handler) logRPC(j *job, rc, rule string) {
	if rule == "" {
		rule = "-"
	}
	h.env.Log.Log("rpc", "conn", j.c.ID(), "id", j.id, "tag", j.tag, "cmd", j.sum, "rc", rc,
		"ms", time.Since(j.start).Milliseconds(), "rule", rule)
}

func cmdSum(cmd string) string {
	s := sha256.Sum256([]byte(cmd))
	return hex.EncodeToString(s[:4])
}

// ResultFrames is the answer of a successful rpc (vectors 17, 18): stdout in pieces of at most piece bytes, the last
// one in RPCRES{ok:true, rc, part, last:true}, the others in RPCPART{part}. Empty stdout = RPCRES part 0 without a
// blob (vector 17 carries a blob because its stdout is not empty; a zero-length blob would say nothing more).
func ResultFrames(id, rc int64, out []byte, piece int) []crp.Frame {
	var fs []crp.Frame
	part := int64(0)
	for len(out) > piece {
		fs = append(fs, crp.NewFrame(crp.RPCPART, crp.Obj{"id": id, "part": part}, out[:piece]))
		out = out[piece:]
		part++
	}
	var blob []byte
	if len(out) > 0 {
		blob = out
	}
	return append(fs, crp.NewFrame(crp.RPCRES, crp.Obj{"id": id, "ok": true, "rc": rc, "part": part, "last": true}, blob))
}

// errFrame is RPCRES{ok:false, code[, rule][, rc], part:0, last:true} (vectors 19–23, 40).
func errFrame(id int64, code, rule string, rc *int64) *crp.Frame {
	h := crp.Obj{"id": id, "ok": false, "code": code, "part": int64(0), "last": true}
	if rule != "" {
		h["rule"] = rule
	}
	if rc != nil {
		h["rc"] = *rc
	}
	f := crp.NewFrame(crp.RPCRES, h, nil)
	return &f
}

// ErrorFrame is errFrame for the golden frame tests.
func ErrorFrame(id int64, code, rule string, rc *int64) crp.Frame {
	return *errFrame(id, code, rule, rc)
}

// dropEnv are the unit variables a child never gets (spec §6.3, §6.4; dodatek 1 A8); CRD_* and SHLVL too.
var dropEnv = map[string]bool{"TMUX": true, "TMUX_PANE": true, "NOTIFY_SOCKET": true, "WATCHDOG_PID": true,
	"WATCHDOG_USEC": true, "INVOCATION_ID": true, "SYSTEMD_EXEC_PID": true, "JOURNAL_STREAM": true, "MANAGERPID": true,
	"GOMEMLIMIT": true, "SHLVL": true}

// preludeKeys are the variables a child takes from the shim prelude (spec §6.4), besides every LC_*.
var preludeKeys = map[string]bool{"PATH": true, "LANG": true, "TZ": true, "XDG_RUNTIME_DIR": true,
	"SSH_CONNECTION": true, "SSH_CLIENT": true}

func lcName(k string) bool {
	if len(k) <= 3 || k[:3] != "LC_" {
		return false
	}
	for i := 3; i < len(k); i++ {
		if c := k[i]; (c < 'A' || c > 'Z') && c != '_' {
			return false
		}
	}
	return true
}

// ofDev counts the running rpcs of a device (h.mu held).
func (h *Handler) ofDev(dev string) int {
	n := 0
	for c, jobs := range h.byConn {
		if c.Dev() == dev {
			n += len(jobs)
		}
	}
	return n
}

// childEnv is the environment of an rpc child (spec §6.4): the unit's environment minus dropEnv and CRD_*, HOME USER
// LOGNAME SHELL, the prelude's PATH LANG LC_* TZ XDG_RUNTIME_DIR SSH_CONNECTION SSH_CLIENT, CRD_RPC_TAG, the marker
// CRD_CHILD=<nonce> and in test mode CRD_TEST_ROOT.
func (h *Handler) childEnv(c daemon.RPCConn, tag string) []string {
	env := map[string]string{}
	for _, kv := range os.Environ() {
		k, v, ok := strings.Cut(kv, "=")
		if !ok || dropEnv[k] || strings.HasPrefix(k, "CRD_") {
			continue
		}
		env[k] = v
	}
	env["HOME"], env["USER"], env["LOGNAME"], env["SHELL"] = h.env.Paths.Home, h.env.User, h.env.User, h.shell
	for k, v := range c.PreludeEnv() {
		if preludeKeys[k] || lcName(k) {
			env[k] = v
		}
	}
	env["CRD_RPC_TAG"] = tag
	env["CRD_CHILD"] = h.nonce
	if h.env.Paths.Test {
		env["CRD_TEST_ROOT"] = h.env.Paths.Root
		// the harness finds the run's processes by CRD_TEST_TAG (sweep, Orphans): a leaked rpc child must not
		// escape it (test mode only; a deviation from the letter of dodatek 1 A8, recorded in the evidence)
		if tt := os.Getenv("CRD_TEST_TAG"); tt != "" {
			env["CRD_TEST_TAG"] = tt
		}
	}
	out := make([]string, 0, len(env))
	for k, v := range env {
		out = append(out, k+"="+v)
	}
	sort.Strings(out)
	return out
}
