package rpc

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

type fconn struct {
	id   string
	ch   chan crp.Frame
	done chan struct{}
	env  map[string]string
	cmd  bool // negotiated rpc.cmd
}

func newConn(id string) *fconn {
	return &fconn{id: id, ch: make(chan crp.Frame, 4096), done: make(chan struct{}),
		env: map[string]string{"PATH": os.Getenv("PATH"), "LC_TIME": "C.UTF-8", "LANG": "C.UTF-8", "TMUX": "/x,1,0"}}
}
func (c *fconn) ID() string                    { return c.id }
func (c *fconn) Send(f crp.Frame)              { c.ch <- f }
func (c *fconn) Done() <-chan struct{}         { return c.done }
func (c *fconn) Feat(n string) bool            { return c.cmd && n == crp.FeatRpcCmd }
func (c *fconn) PreludeEnv() map[string]string { return c.env }
func (c *fconn) Dev() string                   { return "dev-" + strings.SplitN(c.id, "/", 2)[0] }

type rig struct {
	h   *Handler
	p   daemon.Paths
	log string
	r   *testenv.Root
}

func testPaths(t *testing.T, r *testenv.Root) daemon.Paths {
	t.Helper()
	root, err := filepath.EvalSymlinks(r.Dir)
	if err != nil {
		t.Fatal(err)
	}
	p := daemon.Paths{Test: true, Root: root, Home: r.Home, State: filepath.Join(r.Home, "state"), TmuxSock: r.GuardedSocket()}
	if err := os.MkdirAll(p.State, 0o700); err != nil {
		t.Fatal(err)
	}
	return p
}

func newRig(t *testing.T) *rig {
	t.Helper()
	r := testenv.NewRoot(t)
	return newRigOn(t, r, testPaths(t, r))
}

func newRigOn(t *testing.T, r *testenv.Root, p daemon.Paths) *rig {
	t.Helper()
	logPath := filepath.Join(r.Dir, "crd.log")
	lg, err := daemon.OpenLog(logPath)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(lg.Close)
	h, err := New(&daemon.RPCEnv{Paths: p, Log: lg, User: "u"})
	if err != nil {
		t.Fatal(err)
	}
	g := &rig{h: h.(*Handler), p: p, log: logPath, r: r}
	t.Cleanup(func() { g.ended(t) })
	return g
}

// ended waits until every rpc of the test has ended. Gone only asks for it, and a job is gone from running (and its
// answer out) before its goroutine returns, which writes state/children after it has reaped the child: a test that
// did not wait left it writing while the harness removed the test root ("directory not empty", CI 2026-12-28 and
// 12-31). It ends nothing itself: a rpc nobody ends fails the test here.
func (g *rig) ended(t *testing.T) {
	t.Helper()
	done := make(chan struct{})
	go func() { g.h.wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Errorf("%d rpc(s) of the test still running 10 s after it", g.running())
		g.h.Stop()
	}
}

func rpcFrame(id int64, tag, cmd string, ms int64, blob []byte) crp.Frame {
	return crp.NewFrame(crp.RPC, crp.Obj{"id": id, "m": "exec", "tag": tag, "cmd": cmd, "ms": ms, "kind": "short"}, blob)
}

type result struct {
	res   crp.Obj
	out   []byte
	parts int
	at    time.Duration
}

// await collects the frames of rpc id until its RPCRES.
func await(t *testing.T, c *fconn, id int64, within time.Duration) result {
	t.Helper()
	t0 := time.Now()
	var r result
	deadline := time.After(within)
	for {
		select {
		case f := <-c.ch:
			if fid, _ := crp.Int(f.Header, "id"); fid != id {
				t.Fatalf("frame of rpc %d while waiting for %d", fid, id)
			}
			r.out = append(r.out, f.Blob...)
			if f.Type == crp.RPCPART {
				r.parts++
				continue
			}
			r.res, r.at = f.Header, time.Since(t0)
			return r
		case <-deadline:
			t.Fatalf("rpc %d: no RPCRES within %v", id, within)
		}
	}
}

func (g *rig) exec(t *testing.T, c *fconn, id int64, tag, cmd string, ms int64) result {
	t.Helper()
	if err := g.h.Exec(c, rpcFrame(id, tag, cmd, ms, nil)); err != nil {
		t.Fatal(err)
	}
	return await(t, c, id, time.Duration(ms)*time.Millisecond+5*time.Second)
}

func okRC(t *testing.T, r result) int64 {
	t.Helper()
	if ok, _ := r.res["ok"].(bool); !ok {
		t.Fatalf("not ok: %v", r.res)
	}
	rc, _ := crp.Int(r.res, "rc")
	return rc
}

func (g *rig) logText(t *testing.T) string {
	b, _ := os.ReadFile(g.log)
	return string(b)
}

// TestExecRunsLoginShellAndDropsStderr: the login shell (bash: `${F/#~/$HOME}`, which dash refuses), stdin from the
// blob, stderr discarded, rc of the child, one log line without output.
func TestExecRunsLoginShellAndDropsStderr(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "git.status", `F='~/claude-remote'; echo "${F/#~/$HOME}"; echo secret-err >&2; exit 3`, 5000)
	if rc := okRC(t, r); rc != 3 {
		t.Fatalf("rc %d", rc)
	}
	if string(r.out) != g.p.Home+"/claude-remote\n" {
		t.Fatalf("stdout %q", r.out)
	}
	if err := g.h.Exec(c, rpcFrame(2, "health", "cat", 5000, []byte("from-stdin"))); err != nil {
		t.Fatal(err)
	}
	if r := await(t, c, 2, 5*time.Second); string(r.out) != "from-stdin" || okRC(t, r) != 0 {
		t.Fatalf("stdin: %q %v", r.out, r.res)
	}
	lg := g.logText(t)
	if strings.Contains(lg, "secret-err") || strings.Contains(lg, "from-stdin") || strings.Contains(lg, "claude-remote\n") {
		t.Fatalf("output in the log:\n%s", lg)
	}
	if !strings.Contains(lg, "ev=rpc conn=c1 id=1 tag=git.status cmd=") || !strings.Contains(lg, " rc=3 ") {
		t.Fatalf("no rpc log line:\n%s", lg)
	}
}

// TestResultPiecesAndEmpty: stdout over 48 KiB comes in RPCPART pieces, the last in RPCRES; empty stdout is one
// RPCRES part 0 without a blob.
func TestResultPiecesAndEmpty(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "reconcile", "head -c 120000 /dev/zero", 5000)
	if okRC(t, r) != 0 || len(r.out) != 120000 || r.parts != 2 {
		t.Fatalf("len %d parts %d %v", len(r.out), r.parts, r.res)
	}
	if p, _ := crp.Int(r.res, "part"); p != 2 {
		t.Fatalf("final part %d", p)
	}
	r = g.exec(t, c, 2, "health", "true", 5000)
	if okRC(t, r) != 0 || len(r.out) != 0 || r.parts != 0 {
		t.Fatalf("empty: %v", r.res)
	}
}

// TestOutputOver8MiBIsEOutput: over 8 MiB the child runs to its end, no RPCPART, ok:false E_OUTPUT with its rc
// (vector 40), never a partial ok:true.
func TestOutputOver8MiBIsEOutput(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "reconcile", "head -c 9000000 /dev/zero; exit 4", 20000)
	if ok, _ := r.res["ok"].(bool); ok || r.res["code"] != crp.EOutput || r.parts != 0 || len(r.out) != 0 {
		t.Fatalf("%v parts %d out %d", r.res, r.parts, len(r.out))
	}
	if rc, _ := crp.Int(r.res, "rc"); rc != 4 {
		t.Fatalf("rc %d", rc)
	}
	g.h.mu.Lock()
	defer g.h.mu.Unlock()
	if g.h.hostBuf != 0 {
		t.Fatalf("host buffer %d after the end", g.h.hostBuf)
	}
}

func alive(pid int) bool {
	st, err := readStat(pid)
	return err == nil && st.state != 'Z'
}

// TestTimeoutEndsTheWholeGroup: a child and its grandchild that ignore TERM end with KILL to the group by
// ms + 1 s + ε; E_TIMEOUT rc −1.
func TestTimeoutEndsTheWholeGroup(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	cmd := `trap '' TERM; (sleep 30) & echo $! > "$HOME/gc"; sleep 30`
	r := g.exec(t, c, 1, "health", cmd, 500)
	if r.res["code"] != crp.ETimeout {
		t.Fatalf("%v", r.res)
	}
	if rc, _ := crp.Int(r.res, "rc"); rc != -1 {
		t.Fatalf("rc %d", rc)
	}
	if r.at > 500*time.Millisecond+time.Second+700*time.Millisecond {
		t.Fatalf("answered after %v", r.at)
	}
	b, err := os.ReadFile(filepath.Join(g.p.Home, "gc"))
	if err != nil {
		t.Fatal(err)
	}
	gc, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	for i := 0; i < 50 && alive(gc); i++ {
		time.Sleep(20 * time.Millisecond)
	}
	if gc <= 1 || alive(gc) {
		t.Fatalf("grandchild %d survived the group KILL", gc)
	}
}

// TestGrandchildHoldingStdoutDoesNotBlock: setsid/nohup/subshell background children keep the stdout pipe open; the
// rpc still answers shortly after the leader ends.
func TestGrandchildHoldingStdoutDoesNotBlock(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	for i, cmd := range []string{"setsid sleep 3 & echo x", "nohup sleep 3 & echo x", "(sleep 3 &); echo x"} {
		r := g.exec(t, c, int64(i+1), "health", cmd, 10000)
		if okRC(t, r) != 0 || string(r.out) != "x\n" || r.at > 1500*time.Millisecond {
			t.Fatalf("%q: %v %q after %v", cmd, r.res, r.out, r.at)
		}
	}
}

func envOf(out []byte) map[string]string {
	m := map[string]string{}
	for _, kv := range strings.Split(strings.TrimRight(string(out), "\x00"), "\x00") {
		k, v, _ := strings.Cut(kv, "=")
		m[k] = v
	}
	return m
}

// TestChildEnvironmentAndScore: /proc/<pid>/environ of the child is the §6.4 set (dodatek 1 A8), and child and
// grandchild run with oom_score_adj 1000 while the daemon's score stays.
func TestChildEnvironmentAndScore(t *testing.T) {
	for k, v := range map[string]string{"TMUX": "/tmp/tmux-1000/default,1,0", "TMUX_PANE": "%1", "NOTIFY_SOCKET": "/run/x",
		"WATCHDOG_PID": "1", "WATCHDOG_USEC": "1", "INVOCATION_ID": "x", "SYSTEMD_EXEC_PID": "1", "JOURNAL_STREAM": "1:2",
		"MANAGERPID": "1", "GOMEMLIMIT": "1GiB", "SHLVL": "4", "CRD_SECRET": "x", "KEEP_ME": "unit"} {
		t.Setenv(k, v)
	}
	before, _ := os.ReadFile("/proc/self/oom_score_adj")
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "health", "cat /proc/$$/environ; true", 5000) // `; true`: bash -c would exec a lone cat
	env := envOf(r.out)
	for _, k := range []string{"TMUX", "TMUX_PANE", "NOTIFY_SOCKET", "WATCHDOG_PID", "WATCHDOG_USEC", "INVOCATION_ID",
		"SYSTEMD_EXEC_PID", "JOURNAL_STREAM", "MANAGERPID", "GOMEMLIMIT", "SHLVL", "CRD_SECRET"} {
		if _, ok := env[k]; ok {
			t.Errorf("child has %s", k)
		}
	}
	want := map[string]string{"HOME": g.p.Home, "USER": "u", "LOGNAME": "u", "SHELL": g.h.shell, "PATH": c.env["PATH"],
		"LC_TIME": "C.UTF-8", "LANG": "C.UTF-8", "CRD_RPC_TAG": "health", "CRD_CHILD": g.h.nonce,
		"CRD_TEST_ROOT": g.p.Root, "KEEP_ME": "unit"}
	for k, v := range want {
		if env[k] != v {
			t.Errorf("child %s=%q, want %q", k, env[k], v)
		}
	}
	if !testenv.Under(env["HOME"], g.r.Dir) || !testenv.Under(env["TMUX_TMPDIR"], testenv.PkgRoot()) {
		t.Errorf("HOME %q / TMUX_TMPDIR %q outside the test root", env["HOME"], env["TMUX_TMPDIR"])
	}
	r = g.exec(t, c, 2, "health", "cat /proc/$$/oom_score_adj; bash -c 'cat /proc/$$/oom_score_adj'", 5000)
	if string(r.out) != "1000\n1000\n" {
		t.Fatalf("scores %q", r.out)
	}
	if after, _ := os.ReadFile("/proc/self/oom_score_adj"); !bytes.Equal(before, after) {
		t.Fatalf("daemon score %q -> %q", before, after)
	}
}

// TestLimits: 6 running per connection and 16 per host, pids.current over 192, then E_BUSY at once.
func TestLimits(t *testing.T) {
	g := newRig(t)
	conns := []*fconn{newConn("c1"), newConn("c2"), newConn("c3")}
	id := int64(0)
	var busy []int64
	for _, c := range conns {
		for i := 0; i < 7; i++ {
			id++
			if err := g.h.Exec(c, rpcFrame(id, "health", "sleep 1", 5000, nil)); err != nil {
				t.Fatal(err)
			}
		}
	}
	codes := map[string]int{}
	for _, c := range conns {
		for n := 0; n < 7; n++ {
			select {
			case f := <-c.ch:
				code, _ := crp.Str(f.Header, "code")
				codes[code]++
				if code == crp.EBusy {
					fid, _ := crp.Int(f.Header, "id")
					busy = append(busy, fid)
				}
			case <-time.After(10 * time.Second):
				t.Fatal("no answer")
			}
		}
	}
	// conn 1: 6 run, the 7th busy; conn 2: 6 run (12), 7th busy; conn 3: 4 run (16), 3 busy — refused per
	// connection, not only in sum (a cap of 7 per connection gives 16/5 too: review 1 X13)
	sort.Slice(busy, func(a, b int) bool { return busy[a] < busy[b] })
	if codes[""] != 16 || codes[crp.EBusy] != 5 || fmt.Sprint(busy) != "[7 14 19 20 21]" {
		t.Fatalf("answers %v (busy ids %v, want [7 14 19 20 21])", codes, busy)
	}
	g.h.pidsOf = func() int { return 193 }
	c := newConn("c4")
	if r := g.exec(t, c, 100, "health", "true", 5000); r.res["code"] != crp.EBusy {
		t.Fatalf("pids over 192: %v", r.res)
	}
}

// TestHostBufferCap: buffered stdout of all running rpcs stays under 32 MiB; the rpc that would go over gets E_BUSY.
func TestHostBufferCap(t *testing.T) {
	g := newRig(t)
	var conns []*fconn
	for i := 0; i < 5; i++ {
		c := newConn(fmt.Sprintf("c%d", i))
		conns = append(conns, c)
		if err := g.h.Exec(c, rpcFrame(1, "reconcile", "head -c 7500000 /dev/zero; sleep 2", 10000, nil)); err != nil {
			t.Fatal(err)
		}
	}
	busy, ok := 0, 0
	for _, c := range conns {
		r := await(t, c, 1, 15*time.Second)
		switch {
		case r.res["code"] == crp.EBusy:
			busy++
		case r.res["ok"] == true && len(r.out) == 7500000:
			ok++
		default:
			t.Fatalf("%v (%d bytes)", r.res, len(r.out))
		}
	}
	if busy < 1 || ok < 1 || busy+ok != 5 {
		t.Fatalf("busy %d ok %d", busy, ok)
	}
}

// TestPrechecksAndDuplicateID: rule=m:<m>, rule=size (header > 32 KiB, stdin > 256 KiB), rule=nul before deny_scan;
// a refused rpc starts no child; a running id again is a connection error.
func TestPrechecksAndDuplicateID(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	cases := []struct {
		f    crp.Frame
		rule string
	}{
		{crp.NewFrame(crp.RPC, crp.Obj{"id": int64(1), "m": "spawn", "tag": "health", "cmd": "echo", "ms": int64(1000)}, nil), "m:spawn"},
		{rpcFrame(2, "health", "echo "+strings.Repeat("a", 33<<10), 1000, nil), "size"},
		{rpcFrame(3, "health", "cat", 1000, make([]byte, 257<<10)), "size"},
		{rpcFrame(6, "logship", "cat", 1000, []byte("x")), "tag:logship"},
		{rpcFrame(4, "health", "echo a\x00b", 1000, nil), "nul"},
		{rpcFrame(5, "health", "tmux kill-server", 1000, nil), "text:kill-server"},
	}
	for _, x := range cases {
		if err := g.h.Exec(c, x.f); err != nil {
			t.Fatal(err)
		}
		id, _ := crp.Int(x.f.Header, "id")
		r := await(t, c, id, 2*time.Second)
		if r.res["code"] != crp.EDenied || r.res["rule"] != x.rule {
			t.Fatalf("id %d: %v, want rule %s", id, r.res, x.rule)
		}
	}
	if fs, _ := g.h.fugitives(); len(fs) != 0 {
		n := len(fs)
		t.Fatalf("%d children after refusals", n)
	}
	if err := g.h.Exec(c, rpcFrame(9, "health", "sleep 1", 5000, nil)); err != nil {
		t.Fatal(err)
	}
	if err := g.h.Exec(c, rpcFrame(9, "health", "true", 5000, nil)); err == nil {
		t.Fatal("duplicate running id accepted")
	}
	await(t, c, 9, 5*time.Second)
	// the id is free as soon as its RPCRES is out (the client may reuse it at once; a race found by -race timing)
	for i := 0; i < 50; i++ {
		if err := g.h.Exec(c, rpcFrame(9, "health", "true", 5000, nil)); err != nil {
			t.Fatalf("id reused right after its RPCRES (round %d): %v", i, err)
		}
		await(t, c, 9, 5*time.Second)
	}
}

// TestStopEndsChildrenWithoutAnswer: SIGTERM/crd.off end every group (TERM, 1 s, KILL) and send no RPCRES; Gone does
// the same for one connection.
func TestStopEndsChildrenWithoutAnswer(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	if err := g.h.Exec(c, rpcFrame(1, "health", "trap '' TERM; sleep 30", 60000, nil)); err != nil {
		t.Fatal(err)
	}
	time.Sleep(200 * time.Millisecond)
	t0 := time.Now()
	g.h.Stop()
	if d := time.Since(t0); d > 2500*time.Millisecond {
		t.Fatalf("Stop took %v", d)
	}
	select {
	case f := <-c.ch:
		t.Fatalf("answer after Stop: %v", f.Header)
	case <-time.After(100 * time.Millisecond):
	}
	if err := g.h.Exec(c, rpcFrame(2, "health", "true", 1000, nil)); err != nil {
		t.Fatal(err)
	}
	select {
	case f := <-c.ch:
		t.Fatalf("rpc served while stopped: %v", f.Header)
	case <-time.After(200 * time.Millisecond):
	}
	g.h.Resume()
	g.exec(t, c, 3, "health", "true", 1000)
	c2 := newConn("c2")
	if err := g.h.Exec(c2, rpcFrame(1, "health", "sleep 30", 60000, nil)); err != nil {
		t.Fatal(err)
	}
	time.Sleep(200 * time.Millisecond)
	g.h.Gone(c2)
	for i := 0; i < 100 && g.running() > 0; i++ {
		time.Sleep(30 * time.Millisecond)
	}
	if g.running() != 0 {
		t.Fatal("child of a gone connection still running")
	}
}

// held is what the answers not sent yet hold; a job is gone from running before that.
func (g *rig) held() int64 {
	g.h.mu.Lock()
	defer g.h.mu.Unlock()
	return g.h.hostBuf
}

func (g *rig) running() int {
	g.h.mu.Lock()
	defer g.h.mu.Unlock()
	return len(g.h.jobs)
}

// spy replaces kill(2) and counts.
type spy struct {
	mu    sync.Mutex
	calls []string
}

func (s *spy) install(t *testing.T) {
	killHook = func(pid int, sig syscall.Signal) {
		s.mu.Lock()
		s.calls = append(s.calls, fmt.Sprintf("%d/%d", pid, sig))
		s.mu.Unlock()
	}
	t.Cleanup(func() { killHook = nil })
}

func (s *spy) n() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.calls)
}

// marked starts a process (sleep) with the given marker environment, in its own group, as a child of the test.
func marked(t *testing.T, g *rig, extra ...string) (*os.Process, uint64) {
	t.Helper()
	env := append([]string{"HOME=" + g.p.Home, "CRD_TEST_TAG=" + testenv.Tag(), "PATH=" + os.Getenv("PATH")}, extra...)
	devnull, _ := os.Open(os.DevNull)
	defer devnull.Close()
	p, err := start([]string{"/bin/sleep", "30"}, env, g.p.Home, devnull, devnull)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if alive(p.Pid) {
			testenv.Signal(t, p.Pid, syscall.SIGKILL)
		}
		_, _ = p.Wait()
	})
	var st procStat
	for i := 0; i < 100; i++ {
		if st, err = readStat(p.Pid); err == nil && st.comm == "sleep" {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	return p, st.start
}

// TestSignalRefusals: the one signalling function refuses pid 0, 1, −1, 2³¹, its own pid and group, the test runner
// (no marker), a recorded start time that differs, a non-leader for a group signal — 0 signals, CRITICAL each.
func TestSignalRefusals(t *testing.T) {
	g := newRig(t)
	s := &spy{}
	s.install(t)
	m := g.h.markerFor(g.h.nonce)
	runner := os.Getppid()
	rst, _ := readStat(runner)
	self, _ := readStat(os.Getpid())
	p, start := marked(t, g, m...)
	for _, x := range []target{{pid: 0, marker: m}, {pid: 1, marker: m}, {pid: -1, marker: m}, {pid: 1 << 31, marker: m},
		{pid: os.Getpid(), start: self.start, marker: m}, {pid: syscall.Getpgrp(), group: true, marker: m},
		{pid: runner, start: rst.start, marker: m}, {pid: p.Pid, start: start + 1, group: true, marker: m},
		{pid: p.Pid, start: start, group: true, marker: []string{"CRD_CHILD=0000000000000000"}}} {
		if err := g.h.signal(x, syscall.SIGTERM); err == nil {
			t.Errorf("signal %+v not refused", x)
		}
	}
	if s.n() != 0 {
		t.Fatalf("signals sent: %v", s.calls)
	}
	if n := strings.Count(g.logText(t), "ev=CRITICAL signal-refused="); n != 9 {
		t.Fatalf("%d CRITICAL lines:\n%s", n, g.logText(t))
	}
	// pid 0, 1 and −1 fall to the first rule, not to a later check that happens to refuse them too
	for _, pid := range []int{0, 1, -1} {
		if !regexp.MustCompile(fmt.Sprintf(`signal-refused="?pid<=1"? pid=%d `, pid)).MatchString(g.logText(t)) {
			t.Errorf("pid %d not refused by the pid<=1 rule:\n%s", pid, g.logText(t))
		}
	}
	if err := g.h.signal(target{pid: p.Pid, start: start, group: true, marker: m}, syscall.SIGTERM); err != nil || s.n() != 1 {
		t.Fatalf("the matching child: %v %v", err, s.calls)
	}
}

// TestSignalRefusesTheTmuxServer: a target that is the private tmux server (comm "tmux: server") is never signalled.
func TestSignalRefusesTheTmuxServer(t *testing.T) {
	testenv.RequireTmux(t)
	g := newRig(t)
	s := &spy{}
	s.install(t)
	testenv.StartTmux(t, g.r.GuardedSocket(), "a")
	tp := testenv.TmuxPid(t, g.r.GuardedSocket())
	st, err := readStat(tp)
	if err != nil || !strings.HasPrefix(st.comm, "tmux: server") {
		t.Fatalf("private server comm %q %v", st.comm, err)
	}
	if err := g.h.signal(target{pid: tp, start: st.start, group: true, marker: g.h.markerFor(g.h.nonce)}, syscall.SIGTERM); err == nil || s.n() != 0 {
		t.Fatal("tmux server signalled")
	}
	if !strings.Contains(g.logText(t), "signal-refused=tmux-server") {
		t.Fatal(g.logText(t))
	}
}

// TestReapAtStart: TERM to recorded groups that still match and to marked fugitives (a marked process whose record
// has another start time is reached only as a fugitive, never as a group); nothing to a recorded process without
// the marker or with another test root's marker, nothing for another boot; a newer version is moved aside.
func TestReapAtStart(t *testing.T) {
	r := testenv.NewRoot(t)
	p := testPaths(t, r)
	g0 := &rig{p: p, r: r, h: &Handler{env: &daemon.RPCEnv{Paths: p}}}
	mk := func(n string) []string { return g0.h.markerFor(n) }
	rec, rs := marked(t, g0, mk("1111111111111111")...)
	stale, ss := marked(t, g0, mk("2222222222222222")...)
	bare, bs := marked(t, g0)
	fug, _ := marked(t, g0, mk("3333333333333333")...)
	other, _ := marked(t, g0, "CRD_CHILD=4444444444444444", "CRD_TEST_ROOT=/elsewhere")
	recs := []childRec{{rec.Pid, rec.Pid, rs, "1111111111111111"}, {stale.Pid, stale.Pid, ss + 1, "2222222222222222"},
		{bare.Pid, bare.Pid, bs, "5555555555555555"}}
	if err := os.WriteFile(filepath.Join(p.State, "children"), formatChildren(bootID(), recs), 0o600); err != nil {
		t.Fatal(err)
	}
	g := newRigOn(t, r, p)
	if g.h.orphans != 3 {
		t.Fatalf("orphans %d\n%s", g.h.orphans, g.logText(t))
	}
	wait := func(pr *os.Process) string {
		ps, _ := pr.Wait()
		return ps.String()
	}
	if s := wait(rec); s != "signal: terminated" {
		t.Fatalf("recorded child: %s", s)
	}
	if s := wait(fug); s != "signal: terminated" {
		t.Fatalf("fugitive: %s", s)
	}
	if s := wait(stale); s != "signal: terminated" {
		t.Fatalf("stale record, marked: %s", s)
	}
	if lg := g.logText(t); !strings.Contains(lg, fmt.Sprintf("signal-refused=start-time pid=%d", stale.Pid)) ||
		!strings.Contains(lg, fmt.Sprintf("signal-refused=no-marker pid=%d", bare.Pid)) {
		t.Fatalf("no refusal for the stale/bare records:\n%s", lg)
	}
	for _, pr := range []*os.Process{bare, other} {
		if !alive(pr.Pid) {
			t.Fatalf("pid %d signalled", pr.Pid)
		}
	}
	b, _ := os.ReadFile(filepath.Join(p.State, "children"))
	if _, rs, bad := parseChildren(b); bad || len(rs) != 0 {
		t.Fatalf("children after reap: %q", b)
	}
	// another boot: no signal; a newer version: moved aside, clean start
	s := &spy{}
	s.install(t)
	crit := strings.Count(g.logText(t), "ev=CRITICAL")
	_ = os.WriteFile(filepath.Join(p.State, "children"), formatChildren("other-boot", recs[1:2]), 0o600)
	// records of another boot are not even tried: no signal and no refusal of their pids
	if lg := newRigOn(t, r, p).logText(t); !strings.Contains(lg, "children-other-boot records=1") ||
		strings.Count(lg, "ev=CRITICAL") != crit {
		t.Fatalf("another boot's records were tried:\n%s", lg)
	}
	_ = os.WriteFile(filepath.Join(p.State, "children"), []byte("crd-children 2\nboot x\n"), 0o600)
	newRigOn(t, r, p)
	if s.n() != 0 {
		t.Fatalf("signals %v", s.calls)
	}
	bads, _ := filepath.Glob(filepath.Join(p.State, "children.bad.*"))
	if len(bads) != 1 {
		t.Fatalf("bad files %v", bads)
	}
	if ParseChildrenFile(bads[0]) == "" || ParseChildrenFile(filepath.Join(p.State, "children")) != "" {
		t.Fatal("ParseChildrenFile")
	}
}

// TestStatsAndHeartbeat: the stats fields and a heartbeat that stays fresh while a child runs.
func TestStatsAndHeartbeat(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	g.exec(t, c, 1, "health", "true", 1000)
	g.exec(t, c, 2, "nope", "true", 1000)
	got := map[string]string{}
	g.h.Stats(func(k, v string) { got[k] = v })
	for _, k := range []string{"rpc", "rpc_p50_ms", "rpc_p90_ms", "denied", "pids", "orphans"} {
		if _, ok := got[k]; !ok {
			t.Fatalf("stats %v lack %s", got, k)
		}
	}
	if got["rpc"] != "2" || got["denied"] != "1" {
		t.Fatalf("stats %v", got)
	}
	if err := g.h.Exec(c, rpcFrame(3, "health", "sleep 2.5", 5000, nil)); err != nil {
		t.Fatal(err)
	}
	time.Sleep(2200 * time.Millisecond)
	if d := time.Since(g.h.Heartbeat()); d > 1500*time.Millisecond {
		t.Fatalf("heartbeat %v old while a child runs", d)
	}
	await(t, c, 3, 5*time.Second)
}
