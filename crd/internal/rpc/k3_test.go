package rpc

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"

	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Tests of the rpc points of dodatek 5 (round 3).

// Dodatek 5 bod 4 (N1): a start whose login shell fails (rpc-init-failed) still reaps what an earlier start left
// behind: the recorded group and a marked fugitive end, state/children is emptied, New returns the error.
func TestReapRunsWhenTheLoginShellFails(t *testing.T) {
	r := testenv.NewRoot(t)
	p := testPaths(t, r)
	g0 := &rig{p: p, r: r, h: &Handler{env: &daemon.RPCEnv{Paths: p}}}
	rec, rs := marked(t, g0, g0.h.markerFor("1111111111111111")...)
	fug, _ := marked(t, g0, g0.h.markerFor("3333333333333333")...)
	body := formatChildren(bootID(), []childRec{{rec.Pid, rec.Pid, rs, "1111111111111111"}})
	if err := os.WriteFile(filepath.Join(p.State, "children"), body, 0o600); err != nil {
		t.Fatal(err)
	}
	old := loginShell
	t.Cleanup(func() { loginShell = old })
	loginShell = func() (string, error) { return "", errors.New(`login shell "/bin/nope" missing`) }
	logPath := filepath.Join(r.Dir, "crd.log")
	lg, err := daemon.OpenLog(logPath)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(lg.Close)
	if h, err := New(&daemon.RPCEnv{Paths: p, Log: lg, User: "u"}); err == nil || h != nil {
		t.Fatalf("New = %v, %v; want the login shell error", h, err)
	}
	for name, pr := range map[string]*os.Process{"recorded child": rec, "fugitive": fug} {
		ps, _ := pr.Wait()
		if ps.String() != "signal: terminated" {
			t.Fatalf("%s: %s", name, ps)
		}
	}
	b, _ := os.ReadFile(filepath.Join(p.State, "children"))
	if _, recs, bad := parseChildren(b); bad || len(recs) != 0 {
		t.Fatalf("children after the reap: %q", b)
	}
	if lb, _ := os.ReadFile(logPath); !strings.Contains(string(lb), "ev=reap records=1 targets=2 signalled=2 ") {
		t.Fatalf("no reap line:\n%s", lb)
	}
}

// fakeTmuxName puts "tmux: server" into $n without the word deny_scan refuses.
const fakeTmuxName = `n=$(printf 'tm%sx: server' u)`

// Dodatek 5 bod 2 (L3; reviewer probe TestOv2FakeTmuxParentHidesFugitive): a parent that names itself "tmux: server"
// (prctl PR_SET_NAME, its executable is python3; it waits for its child) does not hide a marked fugitive from the next start's reap, neither
// when its executable cannot be read (non-dumpable: an unreadable exe is not tmux). The readable parent itself is
// still refused by its name (CRITICAL, never signalled: not crd's child).
func TestReapsAFugitiveBelowAFakeTmuxServer(t *testing.T) {
	for _, dumpable := range []bool{true, false} {
		t.Run(fmt.Sprint("dumpable=", dumpable), func(t *testing.T) { fugitiveBelowFakeTmux(t, dumpable) })
	}
}

func fugitiveBelowFakeTmux(t *testing.T, dumpable bool) {
	g := newRig(t)
	c := newConn("c1")
	nd := ""
	if !dumpable {
		nd = "\nlibc.prctl(4, 0, 0, 0, 0)"
	}
	py := `import ctypes,os
libc = ctypes.CDLL(None)
libc.prctl(15, bytes([116,109,117,120])+b": server", 0, 0, 0)` + nd + `
p = os.fork()
if p == 0:
    os.execvp("sleep", ["sleep", "3600"])
print(os.getpid(), p, flush=True)
os.waitpid(p, 0)`
	r := g.exec(t, c, 1, "health", `setsid python3 -I -B -c '`+py+`' </dev/null & sleep 0.5; exit 0`, 5000)
	f := strings.Fields(string(r.out))
	if okRC(t, r) != 0 || len(f) != 2 {
		t.Fatalf("%v %q", r.res, r.out)
	}
	parent, _ := strconv.Atoi(f[0])
	child, _ := strconv.Atoi(f[1])
	t.Cleanup(func() {
		// the parent waits for its child and exits with it (a non-dumpable one cannot be told ours by its environ)
		if alive(child) {
			testenv.Signal(t, child, syscall.SIGKILL)
		}
		if !gone(parent, 2*time.Second) && dumpable {
			testenv.Signal(t, parent, syscall.SIGKILL)
		}
	})
	_, exeErr := os.Readlink("/proc/" + strconv.Itoa(parent) + "/exe")
	if st, _ := readStat(child); st.comm != "sleep" || st.ppid != parent || statComm(parent) != "tmux: server" ||
		(exeErr == nil) != dumpable {
		t.Fatalf("setup: parent %d %q (exe err %v), child %d %+v", parent, statComm(parent), exeErr, child, st)
	}
	g2 := newRigOn(t, g.r, g.p) // the next start over the same state
	if !gone(child, 2*time.Second) {
		t.Fatalf("the fugitive %d below a fake tmux server survived the reap:\n%s", child, g2.logText(t))
	}
	lg := g2.logText(t)
	if !strings.Contains(lg, " skipped=0") ||
		dumpable && !strings.Contains(lg, fmt.Sprintf("signal-refused=tmux-server pid=%d ", parent)) {
		t.Fatalf("log:\n%s", lg)
	}
}

// ownTmuxNamedLeader starts rpc id on c whose leader is a sleeping copy of the test binary called "tmux: server" (comm),
// crd's own child.
func ownTmuxNamedLeader(t *testing.T, g *rig, c *fconn, id, ms int64) int {
	t.Helper()
	cmd := fakeTmuxName + `; cp '` + sleeperPath(t) + `' "$HOME/$n"; ` + sleeperEnv + `=30 exec "$HOME/$n"`
	if why := DenyScan("health", cmd); why != "" {
		t.Fatalf("denied: %s", why)
	}
	if err := g.h.Exec(c, rpcFrame(id, "health", cmd, ms, nil)); err != nil {
		t.Fatal(err)
	}
	pid := g.waitLeader(t, c, id)
	for i := 0; i < 200 && statComm(pid) != "tmux: server"; i++ {
		time.Sleep(10 * time.Millisecond)
	}
	if statComm(pid) != "tmux: server" {
		t.Fatalf("leader %d comm %q", pid, statComm(pid))
	}
	return pid
}

// Dodatek 5 bod 2 (L3): crd's own leader named "tmux: server" ends at ms like any other (E_TIMEOUT by ms + 1 s + ε),
// without a CRITICAL refusal.
func TestOwnLeaderNamedTmuxServerEndsAtMs(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	t0 := time.Now()
	pid := ownTmuxNamedLeader(t, g, c, 1, 500)
	r := await(t, c, 1, 15*time.Second)
	if r.res["code"] != crp.ETimeout {
		t.Fatalf("%v", r.res)
	}
	if d := time.Since(t0); d > 500*time.Millisecond+time.Second+700*time.Millisecond {
		t.Fatalf("E_TIMEOUT after %v", d)
	}
	if alive(pid) {
		t.Fatalf("leader %d alive after its E_TIMEOUT", pid)
	}
	g.noCritical(t)
}

// Dodatek 5 bod 2 (L3): Stop (SIGTERM, crd.off) ends crd's own leader named "tmux: server" within 3 s.
func TestOwnLeaderNamedTmuxServerEndsOnStop(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	pid := ownTmuxNamedLeader(t, g, c, 1, 60000)
	t0 := time.Now()
	g.h.Stop()
	if d := time.Since(t0); d > 2500*time.Millisecond {
		t.Fatalf("Stop took %v", d)
	}
	if n := g.running(); n != 0 || !gone(pid, time.Second) {
		t.Fatalf("after Stop: %d job(s), leader %d alive=%v", n, pid, alive(pid))
	}
	g.noCritical(t)
}

func cpuOfProcess() time.Duration {
	var ru syscall.Rusage
	_ = syscall.Getrusage(syscall.RUSAGE_SELF, &ru)
	return time.Duration(ru.Utime.Nano() + ru.Stime.Nano())
}

// groupRound runs 16 rpcs on 3 connections whose leader ends at once and leaves a member started by cmd; it returns
// the CPU the test process spent until all 16 answered (ok, every member gone).
func groupRound(t *testing.T, g *rig, round int, member string) time.Duration {
	t.Helper()
	cmd := member + ` >/dev/null 2>&1 </dev/null & echo $!; sleep 0.2; exit 0`
	conns := []*fconn{newConn(fmt.Sprint("a", round)), newConn(fmt.Sprint("b", round)), newConn(fmt.Sprint("c", round))}
	c0 := cpuOfProcess()
	for i := 0; i < 16; i++ {
		if err := g.h.Exec(conns[i%3], rpcFrame(int64(i+1), "health", cmd, 10000, nil)); err != nil {
			t.Fatal(err)
		}
	}
	out, deadline := map[int64][]byte{}, time.After(15*time.Second)
	for done := 0; done < 16; {
		var f crp.Frame
		select {
		case f = <-conns[0].ch:
		case f = <-conns[1].ch:
		case f = <-conns[2].ch:
		case <-deadline:
			t.Fatalf("round %d: %d of 16 answered", round, done)
		}
		id, _ := crp.Int(f.Header, "id")
		out[id] = append(out[id], f.Blob...)
		if f.Type != crp.RPCRES {
			continue
		}
		done++
		gc, _ := strconv.Atoi(strings.TrimSpace(string(out[id])))
		if ok, _ := f.Header["ok"].(bool); !ok || gc <= 1 || alive(gc) {
			t.Fatalf("round %d rpc %d: %v, member %q", round, id, f.Header, out[id])
		}
	}
	return cpuOfProcess() - c0
}

// Dodatek 5 bod 3 (L4; reviewer measurement TestOv2bEndGroupScanCost): ending the group of a leader that ended by
// itself does not scan /proc on every poll. 16 rpcs whose member ignores TERM (1 s of waiting, then KILL) cost the
// daemon about as much CPU as 16 whose member dies on TERM at once; a scan per 20 ms poll cost ~9× as much
// (6.7 against 0.77 CPU-s on the dev box). The bound is relative, so the size of /proc does not matter.
func TestEndGroupWaitDoesNotScanProcPerPoll(t *testing.T) {
	g := newRig(t)
	dies := groupRound(t, g, 0, `sleep 30`)
	ignores := groupRound(t, g, 1, `(trap '' TERM; exec sleep 30)`)
	t.Logf("CPU of 16 rpcs: member dies on TERM %v, member ignores TERM %v", dies, ignores)
	if ignores > 3*dies+150*time.Millisecond {
		t.Fatalf("a TERM-ignoring member cost %v of CPU against %v (over 3× + 150 ms): /proc scanned per poll", ignores, dies)
	}
	g.noCritical(t)
}

// Dodatek 5 bod 7 (N17b, mutant `case overflow:` without busy survived): once an rpc got E_BUSY from the host
// buffer, its later stdout is read and dropped, never counted again, even when the buffer has room by then. The
// victim ignores TERM (its group lives the 1 s until KILL) and writes again after the holders are gone; the host
// buffer stays empty.
func TestBusyRpcNeverCountsLaterStdout(t *testing.T) {
	g := newRig(t)
	hostBuf := func() int64 {
		g.h.mu.Lock()
		defer g.h.mu.Unlock()
		return g.h.hostBuf
	}
	hold := newConn("hold")
	const each = 8<<20 - 8<<10
	for i := int64(1); i <= 4; i++ {
		if err := g.h.Exec(hold, rpcFrame(i, "health", fmt.Sprintf("head -c %d /dev/zero; sleep 20", each), 30000, nil)); err != nil {
			t.Fatal(err)
		}
	}
	for dl := time.Now().Add(20 * time.Second); hostBuf() < 4*each && time.Now().Before(dl); {
		time.Sleep(20 * time.Millisecond)
	}
	if hostBuf() < 4*each {
		t.Fatalf("host buffer %d, the holders did not fill it", hostBuf())
	}
	v := newConn("victim")
	t0 := time.Now()
	if err := g.h.Exec(v, rpcFrame(9, "health", `trap '' TERM; head -c 100000 /dev/zero; sleep 0.5; head -c 100000 /dev/zero; sleep 5`, 10000, nil)); err != nil {
		t.Fatal(err)
	}
	time.Sleep(150 * time.Millisecond) // the first 100000 bytes do not fit: E_BUSY, its group gets TERM and ignores it
	g.h.Gone(hold)
	for i := 0; i < 100 && (g.running() > 1 || hostBuf() != 0); i++ {
		time.Sleep(10 * time.Millisecond)
	}
	if n := g.running(); n != 1 || hostBuf() != 0 {
		t.Fatalf("holders gone: %d running, host buffer %d", n, hostBuf())
	}
	time.Sleep(time.Until(t0.Add(850 * time.Millisecond))) // the second write (at ~0.5 s) went to the pipe meanwhile
	if n := hostBuf(); n != 0 {
		t.Fatalf("the busy rpc counts %d bytes of later stdout in the host buffer", n)
	}
	if r := await(t, v, 9, 5*time.Second); r.res["code"] != crp.EBusy || len(r.out) != 0 {
		t.Fatalf("%v with %d bytes, want E_BUSY", r.res, len(r.out))
	}
}

// Dodatek 5 bod 2 (L3): exeIsTmux goes by the executable, not the name: a copy called tmux is tmux, also once its
// file was deleted under the running process (a package upgrade under a live server); a "tmux: server" copy of
// the sleeper and this test process are not.
func TestExeIsTmuxGoesByTheExecutable(t *testing.T) {
	r := testenv.NewRoot(t)
	b, err := os.ReadFile(sleeperPath(t))
	if err != nil {
		t.Fatal(err)
	}
	run := func(name string) *os.Process {
		t.Helper()
		p := filepath.Join(r.Dir, name)
		if err := os.WriteFile(p, b, 0o700); err != nil {
			t.Fatal(err)
		}
		devnull, _ := os.Open(os.DevNull)
		defer devnull.Close()
		env := []string{"CRD_TEST_TAG=" + testenv.Tag(), "PATH=" + os.Getenv("PATH"), sleeperEnv + "=30"}
		pr, err := start([]string{p}, env, r.Dir, devnull, devnull)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if alive(pr.Pid) {
				testenv.Signal(t, pr.Pid, syscall.SIGKILL)
			}
			_, _ = pr.Wait()
		})
		for i := 0; i < 100; i++ {
			if exe, _ := os.Readlink("/proc/" + strconv.Itoa(pr.Pid) + "/exe"); exe == p {
				break
			}
			time.Sleep(10 * time.Millisecond)
		}
		return pr
	}
	tm, fake := run(tmuxWord), run("tmux: server")
	if !exeIsTmux(tm.Pid) || exeIsTmux(fake.Pid) || exeIsTmux(os.Getpid()) {
		t.Fatalf("tmux %v, fake %v, self %v", exeIsTmux(tm.Pid), exeIsTmux(fake.Pid), exeIsTmux(os.Getpid()))
	}
	if err := testenv.SafeRemoveAll(filepath.Join(r.Dir, tmuxWord)); err != nil {
		t.Fatal(err)
	}
	if exe, _ := os.Readlink("/proc/" + strconv.Itoa(tm.Pid) + "/exe"); !strings.HasSuffix(exe, " (deleted)") || !exeIsTmux(tm.Pid) {
		t.Fatalf("deleted executable %q: exeIsTmux %v", exe, exeIsTmux(tm.Pid))
	}
}

// Dodatek 5 bod 3 (L4): the cheaper wait still sees a member forked while it waits. The first member ignores TERM,
// starts a second one after 300 ms and exits; the wait scans /proc again once the members it knew are gone, finds
// the second and KILLs it at 1 s, before the answer.
func TestEndGroupFindsAMemberForkedDuringTheWait(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	cmd := `cd "$HOME"; ( trap '' TERM; sleep 0.3; ( exec sleep 30 ) & echo $! > late.pid; exit 0 ) >/dev/null 2>&1 </dev/null & exit 0`
	r := g.exec(t, c, 1, "health", cmd, 10000)
	if okRC(t, r) != 0 {
		t.Fatalf("%v", r.res)
	}
	b, err := os.ReadFile(filepath.Join(g.p.Home, "late.pid"))
	late, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	if err != nil || late <= 1 {
		t.Fatalf("late member: %q %v", b, err)
	}
	if alive(late) {
		t.Fatalf("member %d forked during the wait is alive at the answer (after %v)", late, r.at)
	}
	if r.at < termGrace {
		t.Fatalf("answered after %v, before the KILL at %v", r.at, termGrace)
	}
	g.noCritical(t)
}

// Dodatek 5 bod 3 (L4): a known member that leaves the group while the wait runs (setsid after 300 ms, TERM ignored)
// no longer counts: the wait ends at once, without the 1 s until KILL. The process outlives the rpc as a fugitive
// (docs: only a process that left the group outlives it).
func TestEndGroupStopsWaitingForAMemberThatLeftTheGroup(t *testing.T) {
	g := newRig(t)
	c := newConn("c1")
	cmd := `cd "$HOME"; ( trap '' TERM; exec python3 -I -B -c 'import os,time; open("m.pid","w").write(str(os.getpid())); time.sleep(0.3); os.setsid(); time.sleep(30)' ) >/dev/null 2>&1 </dev/null & exit 0`
	r := g.exec(t, c, 1, "health", cmd, 10000)
	b, _ := os.ReadFile(filepath.Join(g.p.Home, "m.pid"))
	m, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	if m > 1 {
		t.Cleanup(func() {
			if alive(m) {
				testenv.Signal(t, m, syscall.SIGKILL)
			}
		})
	}
	if okRC(t, r) != 0 || m <= 1 {
		t.Fatalf("%v, member %q", r.res, b)
	}
	if st, err := readStat(m); err != nil || st.pgrp != m {
		t.Fatalf("member %d did not lead a group of its own: %+v %v", m, st, err)
	}
	if r.at > 900*time.Millisecond {
		t.Fatalf("answered after %v: the wait went on for a process outside the group", r.at)
	}
	g.noCritical(t)
}
