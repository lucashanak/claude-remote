package rpc

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Tests of the rpc fixes after review 1 (dodatek 4).

func (g *rig) noCritical(t *testing.T) {
	t.Helper()
	if lg := g.logText(t); strings.Contains(lg, "ev=CRITICAL") {
		t.Fatalf("CRITICAL in the log:\n%s", lg)
	}
}

// leaderPid is the recorded leader of the running rpc id on c (0 while not recorded).
func (g *rig) leaderPid(c *fconn, id int64) int {
	g.h.mu.Lock()
	defer g.h.mu.Unlock()
	if j := g.h.byConn[c][id]; j != nil {
		return j.rec.pid
	}
	return 0
}

func (g *rig) waitLeader(t *testing.T, c *fconn, id int64) int {
	t.Helper()
	for i := 0; i < 250; i++ {
		if pid := g.leaderPid(c, id); pid > 0 {
			return pid
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("rpc %d: no recorded leader", id)
	return 0
}

func statComm(pid int) string {
	st, _ := readStat(pid)
	return st.comm
}

func gone(pid int, within time.Duration) bool {
	for t0 := time.Now(); time.Since(t0) < within; time.Sleep(20 * time.Millisecond) {
		if !alive(pid) {
			return true
		}
	}
	return !alive(pid)
}

// Dodatek 4 bod 1 (K1, advA 2): a leader whose environment has no marker any more (`env -i`, a non-dumpable
// process whose environ cannot be read) is crd's own unreaped child and still ends at ms + 1 s; no CRITICAL.
func TestOwnChildWithoutMarkerEndsAtTimeout(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	for i, x := range []struct {
		cmd string
		ms  int64
	}{
		{"env -i sleep 6", 300},
		{`exec python3 -I -B -c 'import ctypes,time; ctypes.CDLL(None).prctl(4,0,0,0,0); time.sleep(6)'`, 1000},
	} {
		r := g.exec(t, c, int64(i+1), "health", x.cmd, x.ms)
		if r.res["code"] != crp.ETimeout {
			t.Fatalf("%q: %v", x.cmd, r.res)
		}
		if limit := time.Duration(x.ms)*time.Millisecond + time.Second + 700*time.Millisecond; r.at > limit {
			t.Fatalf("%q: E_TIMEOUT after %v, over ms + 1 s + ε = %v", x.cmd, r.at, limit)
		}
	}
	g.noCritical(t)
}

// Dodatek 4 bod 1: Stop (SIGTERM, crd.off) ends a leader without a marker too, and nothing outlives it.
func TestOwnChildWithoutMarkerEndsOnStop(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	if err := g.h.Exec(c, rpcFrame(1, "health", "env -i sleep 30", 60000, nil)); err != nil {
		t.Fatal(err)
	}
	pid := g.waitLeader(t, c, 1)
	for i := 0; i < 100 && (hasAll(environOf(pid), g.h.markerFor(g.h.nonce)) || !strings.HasPrefix(statComm(pid), "sleep")); i++ {
		time.Sleep(10 * time.Millisecond) // until `env -i` has exec'd sleep without the marker
	}
	if hasAll(environOf(pid), g.h.markerFor(g.h.nonce)) {
		t.Fatal("the leader still carries the marker; the test proves nothing")
	}
	t0 := time.Now()
	g.h.Stop()
	if d := time.Since(t0); d > 2500*time.Millisecond {
		t.Fatalf("Stop took %v", d)
	}
	if !gone(pid, time.Second) || g.running() != 0 {
		t.Fatalf("leader %d without a marker survived Stop (running %d)", pid, g.running())
	}
	g.noCritical(t)
}

// Dodatek 4 bod 1 (advA 7): a connection that ends right after the start (a duplicate id does that) ends its child
// while the child may be inside one of its execs (choom → shell → sleep), environ empty for a moment: a clean TERM,
// no CRITICAL refusal. The window is short: on the old code this fails only in some runs (the deterministic proof of
// the same rule is TestOwnChildWithoutMarkerEndsAtTimeout).
func TestNoCriticalForOwnChildInTheExecWindow(t *testing.T) {
	g := newRig(t)
	for i := 0; i < 120; i++ {
		for k := 0; k < 200 && g.running() >= maxPerHost-2; k++ {
			time.Sleep(5 * time.Millisecond)
		}
		c := newConn(fmt.Sprintf("d%d", i))
		if err := g.h.Exec(c, rpcFrame(1, "health", "exec sleep 2", 5000, nil)); err != nil {
			t.Fatal(err)
		}
		time.Sleep(time.Duration(i%20) * 250 * time.Microsecond) // across the choom → shell → sleep execs
		g.h.Gone(c)
	}
	for i := 0; i < 300 && g.running() > 0; i++ {
		time.Sleep(10 * time.Millisecond)
	}
	if g.running() != 0 {
		t.Fatalf("%d rpcs still running", g.running())
	}
	g.noCritical(t)
}

// Dodatek 4 bod 2 (advA 1): the host buffer runs out on stdout written after the leader ended; the rpc is E_BUSY,
// never ok:true with an empty or cut stdout (scenario of TestAdvA_PartialOKUnderHostBuffer).
func TestBusyAfterTheLeaderEndedIsNeverOK(t *testing.T) {
	g := newRig(t)
	hostBuf := func() int64 {
		g.h.mu.Lock()
		defer g.h.mu.Unlock()
		return g.h.hostBuf
	}
	for round := 0; round < 5; round++ {
		c := newConn(fmt.Sprintf("hold%d", round))
		const each = 8<<20 - 8<<10
		for i := int64(1); i <= 4; i++ {
			if err := g.h.Exec(c, rpcFrame(i, "health", fmt.Sprintf("head -c %d /dev/zero; sleep 20", each), 30000, nil)); err != nil {
				t.Fatal(err)
			}
		}
		for dl := time.Now().Add(20 * time.Second); hostBuf() < 4*each && time.Now().Before(dl); {
			time.Sleep(20 * time.Millisecond)
		}
		if hostBuf() < 4*each {
			t.Fatalf("round %d: host buffer %d, the holders did not fill it", round, hostBuf())
		}
		v := newConn(fmt.Sprintf("victim%d", round))
		if err := g.h.Exec(v, rpcFrame(9, "health", "(sleep 0.05; head -c 60000 /dev/zero) & exit 0", 5000, nil)); err != nil {
			t.Fatal(err)
		}
		r := await(t, v, 9, 10*time.Second)
		if r.res["code"] != crp.EBusy || len(r.out) != 0 {
			t.Fatalf("round %d: %v with %d bytes, want E_BUSY", round, r.res, len(r.out))
		}
		g.h.Gone(c)
		for i := 0; i < 200 && (g.running() > 0 || g.held() != 0); i++ {
			time.Sleep(20 * time.Millisecond)
		}
	}
}

// Dodatek 4 bod 3 (advA 4): fd 2 of the child is /dev/null open for writing; a program's diagnostics never land in
// the first file it opens.
func TestStderrOfTheChildIsDevNull(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "health", `cd "$HOME"; awk 'BEGIN{print "data" > "f3.txt"; print "DIAG" > "/dev/stderr"; close("f3.txt")}'; cat f3.txt; readlink /proc/$$/fd/2`, 5000)
	if okRC(t, r) != 0 || string(r.out) != "data\n/dev/null\n" {
		t.Fatalf("stdout %q", r.out)
	}
}

// Dodatek 4 bod 4 (advA 5): the group of a leader that ended by itself ends too (TERM, up to 1 s, KILL), before the
// answer; a member that ignores TERM ends by KILL. state/children is empty afterwards.
func TestGroupEndsAfterTheLeaderEnded(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	for i, x := range []struct {
		cmd     string
		atLeast time.Duration
	}{
		{`sleep 60 >/dev/null 2>&1 </dev/null & echo $!`, 0},
		{`(trap '' TERM; exec sleep 60) >/dev/null 2>&1 </dev/null & echo $!`, termGrace},
	} {
		r := g.exec(t, c, int64(i+1), "health", x.cmd, 10000)
		if okRC(t, r) != 0 {
			t.Fatalf("%q: %v", x.cmd, r.res)
		}
		gc, _ := strconv.Atoi(strings.TrimSpace(string(r.out)))
		if gc <= 1 || alive(gc) {
			t.Fatalf("%q: member %d of the group alive at the answer", x.cmd, gc)
		}
		if r.at < x.atLeast || r.at > x.atLeast+1500*time.Millisecond {
			t.Fatalf("%q: answered after %v", x.cmd, r.at)
		}
	}
	b, _ := os.ReadFile(filepath.Join(g.p.State, "children"))
	if _, rs, bad := parseChildren(b); bad || len(rs) != 0 {
		t.Fatalf("children %q", b)
	}
	g.noCritical(t)
}

// Dodatek 4 bod 24 (X08; reviewer probe rev_probe_rpc_test.go): at the timeout the leader dies on TERM and a
// grandchild ignores it; the group KILL still ends the grandchild.
func TestTimeoutKillsATermIgnoringGrandchildOfADyingLeader(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "health", `(trap '' TERM; exec sleep 30) & echo $! > "$HOME/gc"; sleep 30`, 500)
	if r.res["code"] != crp.ETimeout {
		t.Fatalf("%v", r.res)
	}
	b, err := os.ReadFile(filepath.Join(g.p.Home, "gc"))
	if err != nil {
		t.Fatal(err)
	}
	gc, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	if gc <= 1 || !gone(gc, 2*time.Second) {
		t.Fatalf("grandchild %d survived the timeout", gc)
	}
}

// Dodatek 4 bod 5 (K6, advA 8): a Stop or a Gone that runs between Exec's checks and the admission of the job
// (seam beforeAdmit) leaves no running job and sends nothing.
func TestExecRacingStopOrGoneStartsNothing(t *testing.T) {
	g := newRig(t)
	t.Cleanup(func() { beforeAdmit = nil })
	c := newConn("c1")
	beforeAdmit = func() { g.h.Stop() }
	if err := g.h.Exec(c, rpcFrame(1, "health", "sleep 30", 60000, nil)); err != nil {
		t.Fatal(err)
	}
	if n := g.running(); n != 0 {
		t.Fatalf("Stop during the checks: %d job(s) running", n)
	}
	g.h.Resume()
	c2 := newConn("c2")
	beforeAdmit = func() { close(c2.done); g.h.Gone(c2) }
	if err := g.h.Exec(c2, rpcFrame(1, "health", "sleep 30", 60000, nil)); err != nil {
		t.Fatal(err)
	}
	if n := g.running(); n != 0 {
		t.Fatalf("Gone during the checks: %d job(s) running", n)
	}
	beforeAdmit = nil
	select {
	case f := <-c.ch:
		t.Fatalf("answer %v", f.Header)
	case f := <-c2.ch:
		t.Fatalf("answer %v", f.Header)
	case <-time.After(200 * time.Millisecond):
	}
	g.exec(t, newConn("c3"), 1, "health", "true", 1000) // the handler still serves
}

// Dodatek 4 bod 7 (advA 3): the start-up reap never touches a tmux server an rpc child started, nor its panes,
// although they carry the marker; it counts them as skipped.
func TestReapSkipsATmuxServerAndItsPanes(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	p := testPaths(t, r)
	sock := p.TmuxSock
	if err := os.MkdirAll(filepath.Dir(sock), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { testenv.KillTmux(t, sock) })
	g := newRigOn(t, r, p)
	c := newConn("c1")
	// the socket path comes over stdin; the command passes deny_scan only through a wrapper (advA 6, out of B1b)
	cmd := `S=$(cat); T=tmux; env $T -S "$S" -f /dev/null new -d -s claude-server-x 'sleep 3600'; echo started`
	if err := g.h.Exec(c, rpcFrame(1, "redraw", cmd, 10000, []byte(sock))); err != nil {
		t.Fatal(err)
	}
	if res := await(t, c, 1, 15*time.Second); okRC(t, res) != 0 || string(res.out) != "started\n" {
		t.Fatalf("start via rpc: %v %q", res.res, res.out)
	}
	out, err := testenv.Tmux(t, sock, "list-panes", "-a", "-F", "#{pane_pid}")
	pane, _ := strconv.Atoi(strings.TrimSpace(out))
	if err != nil || pane <= 1 {
		t.Fatalf("pane: %q %v", out, err)
	}
	if !hasAll(environOf(pane), g.h.markerFor(g.h.nonce)) {
		t.Fatalf("the pane does not carry the marker; the test proves nothing")
	}
	g2 := newRigOn(t, r, p) // the next start of the daemon
	time.Sleep(300 * time.Millisecond)
	if !alive(pane) {
		t.Fatalf("the reap ended pane %d:\n%s", pane, g2.logText(t))
	}
	if out, err := testenv.Tmux(t, sock, "has-session", "-t", "=claude-server-x"); err != nil {
		t.Fatalf("session gone: %q %v", out, err)
	}
	if lg := g2.logText(t); !strings.Contains(lg, "ev=reap ") || strings.Contains(lg, " skipped=0") ||
		!strings.Contains(lg, " signalled=0 ") {
		t.Fatalf("no reap line with skipped processes:\n%s", lg)
	}
}

// Dodatek 4 bod 13 (K5; reviewer probe TestProbeReapDeadRecordIsCritical inverted): a record whose leader is gone
// (the normal case after a crash) is info, not CRITICAL.
func TestReapOfAGoneRecordIsInfo(t *testing.T) {
	r := testenv.NewRoot(t)
	p := testPaths(t, r)
	pid := 0
	for cand := 4190001; cand < 4190100; cand++ {
		if _, err := os.Stat("/proc/" + strconv.Itoa(cand)); err != nil {
			pid = cand
			break
		}
	}
	if pid == 0 {
		t.Fatal("no free pid found")
	}
	body := formatChildren(bootID(), []childRec{{pid: pid, pgid: pid, start: 12345, nonce: "0123456789abcdef"}})
	if err := os.WriteFile(filepath.Join(p.State, "children"), body, 0o600); err != nil {
		t.Fatal(err)
	}
	g := newRigOn(t, r, p)
	g.noCritical(t)
	if !strings.Contains(g.logText(t), fmt.Sprintf("ev=reap-gone pid=%d ", pid)) {
		t.Fatalf("no reap-gone line:\n%s", g.logText(t))
	}
}

func umaskOf(pid string) string {
	b, _ := os.ReadFile("/proc/" + pid + "/status")
	for _, l := range strings.Split(string(b), "\n") {
		if v, ok := strings.CutPrefix(l, "Umask:"); ok {
			return strings.TrimSpace(v)
		}
	}
	return "?"
}

// Dodatek 4 bod 15 (advA 9): the child runs with the exec channel's umask 0022 while the daemon keeps 0077.
func TestChildUmaskIsTheExecChannels(t *testing.T) {
	old := syscall.Umask(0o077) // what Serve sets for the daemon's own files
	t.Cleanup(func() { syscall.Umask(old) })
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "health", `umask; cd "$HOME"; : > f; stat -c %a f`, 5000)
	if string(r.out) != "0022\n644\n" {
		t.Fatalf("child: %q", r.out)
	}
	if u := umaskOf("self"); u != "0077" {
		t.Fatalf("daemon umask %s after the rpc", u)
	}
}

// Dodatek 4 bod 28 (X11): ms over 120 s is clipped to 120 s (logged), not refused.
func TestMsIsClippedTo120s(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	if err := g.h.Exec(c, rpcFrame(1, "health", "sleep 0.5", 1_000_000_000, nil)); err != nil {
		t.Fatal(err)
	}
	g.h.mu.Lock()
	j := g.h.byConn[c][1]
	ms := int64(-1)
	if j != nil {
		ms = j.ms
	}
	g.h.mu.Unlock()
	if ms != maxMs {
		t.Fatalf("ms of the running job %d, want %d", ms, maxMs)
	}
	if r := await(t, c, 1, 5*time.Second); okRC(t, r) != 0 {
		t.Fatalf("%v", r.res)
	}
	if !strings.Contains(g.logText(t), "ev=rpc-ms-clipped conn=c1 id=1 ms=1000000000") {
		t.Fatalf("no clip line:\n%s", g.logText(t))
	}
}

// Dodatek 4 bod 28 (X12): exactly 8 MiB of stdout is a result, 8 MiB + 1 is E_OUTPUT.
func TestStdoutLimitIsExactly8MiB(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	r := g.exec(t, c, 1, "reconcile", fmt.Sprintf("head -c %d /dev/zero", maxStdout), 20000)
	if okRC(t, r) != 0 || len(r.out) != maxStdout {
		t.Fatalf("8 MiB: %v with %d bytes", r.res, len(r.out))
	}
	r = g.exec(t, c, 2, "reconcile", fmt.Sprintf("head -c %d /dev/zero", maxStdout+1), 20000)
	if r.res["code"] != crp.EOutput || len(r.out) != 0 {
		t.Fatalf("8 MiB + 1: %v with %d bytes", r.res, len(r.out))
	}
}
