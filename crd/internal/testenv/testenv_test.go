package testenv

import (
	"bytes"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

// The victim (TestGuardVictim) runs under this binary's lock: it must not wait for it.
func TestMain(m *testing.M) {
	if home := os.Getenv("TESTENV_FAKE_HOME"); home != "" { // the child of TestCanaryStartsAfterTheLock
		homeOf = func() (string, error) { return home, nil }
		os.Exit(run(func() int {
			if os.Getenv("TESTENV_WRITES") != "" {
				if err := os.WriteFile(filepath.Join(home, ".claude-remote", "crd", "by-the-tests"), nil, 0o600); err != nil {
					panic(err)
				}
			}
			return 0
		}, Options{TmuxLock: true}))
	}
	Main(m, Options{TmuxLock: os.Getenv(victimEnv) == ""})
}

// The canary reports what the tests did, not what others did while this run waited for the lock.
func TestCanaryStartsAfterTheLock(t *testing.T) {
	for _, writes := range []string{"", "1"} {
		r := NewRoot(t)
		home := filepath.Join(r.Dir, "home")
		crd := filepath.Join(home, ".claude-remote", "crd")
		for _, d := range []string{crd, filepath.Join(home, ".cache")} {
			if err := os.MkdirAll(d, 0o700); err != nil {
				t.Fatal(err)
			}
		}
		lock, err := os.Create(filepath.Join(home, ".cache", "crit-integration.lock"))
		if err != nil {
			t.Fatal(err)
		}
		if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX); err != nil {
			t.Fatal(err)
		}
		cmd := Command(t, []string{"TESTENV_FAKE_HOME=" + home, "TESTENV_WRITES=" + writes}, os.Args[0])
		var out strings.Builder
		cmd.Stdout, cmd.Stderr = &out, &out
		if err := cmd.Start(); err != nil {
			t.Fatal(err)
		}
		waits := func() bool {
			b, _ := os.ReadFile("/proc/locks")
			for _, l := range strings.Split(string(b), "\n") {
				if f := strings.Fields(l); len(f) > 5 && f[1] == "->" && f[5] == strconv.Itoa(cmd.Process.Pid) {
					return true
				}
			}
			return false
		}
		for end := time.Now().Add(30 * time.Second); !waits(); time.Sleep(10 * time.Millisecond) {
			if time.Now().After(end) {
				t.Fatal("the child does not wait for the lock")
			}
		}
		if err := os.WriteFile(filepath.Join(crd, "by-others"), nil, 0o600); err != nil {
			t.Fatal(err)
		}
		lock.Close()
		err = cmd.Wait()
		if strings.Contains(out.String(), "by-others") {
			t.Errorf("reported what happened during the wait:\n%s", out.String())
		}
		if writes != "" && (err == nil || !strings.Contains(out.String(), "by-the-tests")) {
			t.Errorf("did not report what the tests wrote: %v\n%s", err, out.String())
		}
	}
}

func TestEnvironmentIsPrivate(t *testing.T) {
	for _, k := range []string{"TMUX", "TMUX_PANE", "NOTIFY_SOCKET", "INVOCATION_ID", "DBUS_SESSION_BUS_ADDRESS", "XDG_CACHE_HOME"} {
		if _, ok := os.LookupEnv(k); ok {
			t.Errorf("%s still set", k)
		}
	}
	for _, kv := range os.Environ() {
		if strings.HasPrefix(kv, "CLAUDE") {
			t.Errorf("%s still set", strings.SplitN(kv, "=", 2)[0])
		}
	}
	if !Under(os.Getenv("HOME"), PkgRoot()) || !Under(os.Getenv("TMUX_TMPDIR"), PkgRoot()) || !Under(os.Getenv("XDG_RUNTIME_DIR"), PkgRoot()) {
		t.Fatal("HOME/TMUX_TMPDIR/XDG_RUNTIME_DIR not under the test root")
	}
	if os.Getenv("CRD_TEST_TAG") != Tag() || len(Tag()) != 16 {
		t.Fatal("run tag missing")
	}
}

// D-H2: tmux resolves to the repo shim, and the shim refuses the live socket without connecting (exit 97).
func TestTmuxIsTheShimAndRefusesTheLiveSocket(t *testing.T) {
	lp, err := exec.LookPath("tmux")
	if err != nil || lp != filepath.Join(RepoRoot(), "scripts", "test-shims", "tmux") {
		t.Fatalf("tmux on PATH = %q, %v", lp, err)
	}
	live := filepath.Join("/tmp", "tmux-"+strconv.Itoa(os.Getuid()), "default")
	cmd := Command(t, nil, "tmux", "-S", live, "list-sessions")
	err = cmd.Run()
	ee, ok := err.(*exec.ExitError)
	if !ok || ee.ExitCode() != 97 {
		t.Fatalf("shim with the live socket: %v (want exit 97)", err)
	}
}

func TestUnderIsStrictAndResolvesLinks(t *testing.T) {
	r := NewRoot(t)
	if Under(r.Dir, r.Dir) {
		t.Error("a root is not under itself")
	}
	if !Under(filepath.Join(r.Home, "x", "y"), r.Dir) {
		t.Error("non-existing child not under root")
	}
	if Under(r.Dir+"x", r.Dir) || Under("/", r.Dir) || Under(r.Dir+"/../..", r.Dir) {
		t.Error("prefix or parent accepted")
	}
	SafeSymlink(t, r.Home, filepath.Join(r.Tmp, "home-link"))
	if !Under(filepath.Join(r.Tmp, "home-link", "f"), r.Dir) {
		t.Error("link inside the root not resolved")
	}
}

func TestSafeRemoveAllRefusesLinkedAncestorsAndOutsidePaths(t *testing.T) {
	r := NewRoot(t)
	inner := filepath.Join(r.Home, "a", "b")
	if err := os.MkdirAll(inner, 0o700); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(r.Tmp, "via")
	SafeSymlink(t, filepath.Join(r.Home, "a"), link)
	if err := SafeRemoveAll(filepath.Join(link, "b")); err == nil {
		t.Fatal("removal through a linked ancestor allowed")
	}
	if _, err := os.Stat(inner); err != nil {
		t.Fatal("target behind the link was removed")
	}
	if err := SafeRemoveAll(filepath.Dir(PkgRoot())); err == nil {
		t.Fatal("removal outside the test root allowed")
	}
	if err := SafeRemoveAll(filepath.Join(r.Home, "a")); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(inner); !os.IsNotExist(err) {
		t.Fatal("not removed")
	}
	// Go's RemoveAll does not follow a link inside the tree (the link is unlinked, its target stays).
	keep := filepath.Join(r.Tmp, "keep")
	if err := os.Mkdir(keep, 0o700); err != nil {
		t.Fatal(err)
	}
	tree := filepath.Join(r.Home, "tree")
	_ = os.Mkdir(tree, 0o700)
	SafeSymlink(t, keep, filepath.Join(tree, "l"))
	if err := SafeRemoveAll(tree); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(keep); err != nil {
		t.Fatal("RemoveAll followed a link inside the tree")
	}
}

func TestWalkLinksReportsALinkLeavingItsRoot(t *testing.T) {
	r := NewRoot(t)
	sub := filepath.Join(r.Home, "sub")
	_ = os.Mkdir(sub, 0o700)
	SafeSymlink(t, r.Tmp, filepath.Join(sub, "out"))
	SafeSymlink(t, "inside", filepath.Join(sub, "in"))
	bad := walkLinks(sub)
	if len(bad) != 1 || !strings.Contains(bad[0], "out") {
		t.Fatalf("walkLinks(%s) = %v", sub, bad)
	}
}

func TestCommandPanicsOnAChildOutsideTheRoot(t *testing.T) {
	defer func() {
		if recover() == nil {
			t.Fatal("no panic for HOME outside the root")
		}
	}()
	Command(t, []string{"HOME=/"}, "true")
}

func TestSignalRefusesAForeignPid(t *testing.T) {
	if ours(1) || ours(os.Getppid()) {
		t.Fatal("pid 1 or the parent counted as ours")
	}
	cmd := Command(t, nil, "sleep", "30")
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	Signal(t, cmd.Process.Pid, 9)
	_ = cmd.Wait()
}

func TestRootPathsFitSunPath(t *testing.T) {
	r := NewRoot(t)
	if len(r.Sock()) > 100 || len(r.GuardedSocket()) > 100 {
		t.Fatalf("socket paths too long: %d %d", len(r.Sock()), len(r.GuardedSocket()))
	}
}

// A-F15: a test base (GOTMPDIR) inside the live tmux directory or the app's live trees is refused, also through a
// link; a private directory elsewhere is fine.
func TestCheckBaseRefusesLiveDirectories(t *testing.T) {
	r := NewRoot(t)
	home := filepath.Join(r.Dir, "home")
	for _, d := range []string{".claude-remote/crd", ".cache/claude-remote", ".claude"} {
		if err := os.MkdirAll(filepath.Join(home, d), 0o700); err != nil {
			t.Fatal(err)
		}
	}
	SafeSymlink(t, filepath.Join(home, ".claude-remote"), filepath.Join(r.Dir, "lnk"))
	uid := os.Getuid()
	for _, b := range []string{fmt.Sprintf("/tmp/tmux-%d", uid), fmt.Sprintf("/tmp/tmux-%d/x", uid),
		filepath.Join(home, ".claude-remote"), filepath.Join(home, ".claude-remote", "crd", "t"),
		filepath.Join(home, ".cache", "claude-remote", "t"), filepath.Join(home, ".claude", "x"), filepath.Join(r.Dir, "lnk", "t")} {
		if err := CheckBase(b, home, uid); err == nil {
			t.Errorf("base %s accepted", b)
		}
	}
	for _, b := range []string{filepath.Join(r.Dir, "ok"), filepath.Join(home, ".claude-remote-other")} {
		if err := CheckBase(b, home, uid); err != nil {
			t.Errorf("base %s refused: %v", b, err)
		}
	}
	if err := SafeRemoveAll(filepath.Join(r.Dir, "lnk")); err != nil {
		t.Fatal(err)
	}
}

// A3 (for the sess tests of celek S): the fake tmux prints the listing with the call's nonce, answers -V, fails any
// other verb, and listens on the guarded socket.
func TestFakeTmuxListing(t *testing.T) {
	r := NewRoot(t)
	sock := r.GuardedSocket()
	dir := FakeTmuxListing(t, r, sock)
	SetFakeListing(t, dir, "ls", "NONCE:100:1:0:claude-server-a", "NONCE:101:0:1:claude-server-b")
	SetFakeListing(t, dir, "lp", "NONCE:%1:4242:sleep")
	out, err := Tmux(t, sock, "list-sessions", "-F", "Nq7:#{session_id}:#{session_name}")
	if err != nil || out != "Nq7:100:1:0:claude-server-a\nNq7:101:0:1:claude-server-b\n" {
		t.Fatalf("list-sessions %q %v", out, err)
	}
	if out, err := Tmux(t, sock, "list-panes", "-a", "-F", "Zz:#{pane_id}"); err != nil || out != "Zz:%1:4242:sleep\n" {
		t.Fatalf("list-panes %q %v", out, err)
	}
	if out, err := Tmux(t, sock, "-V"); err == nil || out != "" {
		t.Fatalf("-V behind -f/-S is not the version query: %q %v", out, err)
	}
	if _, err := Tmux(t, sock, "has-session", "-t", "=x"); err == nil {
		t.Fatal("a verb without a listing succeeded")
	}
	if st, err := os.Lstat(sock); err != nil || st.Mode()&os.ModeSocket == 0 {
		t.Fatalf("guarded socket %v %v", st, err)
	}
	lp, err := exec.LookPath("tmux")
	if err != nil || lp != filepath.Join(dir, "tmux") {
		t.Fatalf("tmux on PATH = %q, %v", lp, err)
	}
	v, err := Command(t, nil, lp, "-V").Output()
	if err != nil || string(v) != "tmux 3.5a\n" {
		t.Fatalf("-V %q %v", v, err)
	}
}

// dodatek 2 KH-6: the canary asks "did the test write?", not "does crd exist?": an installed live crd (its log,
// run/ and state/) passes; a new file, a changed file (also mtime only), crd.off or a rotation temp of ours fails.
func TestCanaryLiveFilesTestWroteNothing(t *testing.T) {
	r := NewRoot(t)
	home := r.Home
	cr := filepath.Join(home, ".claude-remote")
	crd := filepath.Join(cr, "crd")
	write := func(rel, s string) {
		t.Helper()
		p := filepath.Join(crd, rel)
		if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(s), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	check := func(name string, b liveFiles, want string) {
		t.Helper()
		d := compareLive(b, takeLive(home), tag)
		got := strings.Join(d, "\n")
		if want == "" && len(d) != 0 || want != "" && !strings.Contains(got, want) {
			t.Fatalf("%s: diffs %q, want %q", name, got, want)
		}
	}
	// no live crd: the directory appearing at all is a test that wrote there, even only its log
	b := takeLive(home)
	write("crd.log", "x\n")
	check("crd appeared", b, "new file under ~/.claude-remote/crd during the run: crd.log")
	// an installed crd: it may append its log, cut it, and rewrite run/ and state/
	write("bin/crd", "binary")
	write("run/crd.sock", "")
	write("state/children", "crd-children 1\n")
	b = takeLive(home)
	write("crd.log", "x\ny\n")
	write("crd.log.cut", "x\n")
	write("state/children", "crd-children 1\nboot b\n")
	write("state/new", "")
	check("live crd at work", b, "")
	// a file of the install changed with the same size: mtime alone is enough
	b = takeLive(home)
	old := time.Now().Add(-time.Hour)
	if err := os.Chtimes(filepath.Join(crd, "bin", "crd"), old, old); err != nil {
		t.Fatal(err)
	}
	check("mtime only", b, "bin/crd changed during the run")
	b = takeLive(home)
	write("bin/crd.new", "")
	check("new file", b, "new file under ~/.claude-remote/crd during the run: bin/crd.new")
	b = takeLive(home)
	if err := os.WriteFile(filepath.Join(cr, "crd.off"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	check("crd.off", b, "crd.off changed")
	// rotation temps: a live process's that is not of this run is tolerated; ours or a dead pid's is not
	b = takeLive(home)
	foreign := filepath.Join(cr, "events.rot.crd."+strconv.Itoa(os.Getppid()))
	if err := os.WriteFile(foreign, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	check("foreign rotation in flight", b, "")
	child := Command(t, nil, "sleep", "30") // a process of this run (its environ carries CRD_TEST_TAG)
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { Signal(t, child.Process.Pid, 9); _ = child.Wait() }()
	own := filepath.Join(cr, "events.rot.crd."+strconv.Itoa(child.Process.Pid))
	if err := os.WriteFile(own, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	check("our rotation temp", b, own)
	cmd := Command(t, nil, "true")
	if err := cmd.Run(); err != nil {
		t.Fatal(err)
	}
	b = takeLive(home)
	dead := filepath.Join(cr, "events.rot.crd."+strconv.Itoa(cmd.Process.Pid))
	if err := os.WriteFile(dead, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	check("dead pid's rotation temp", b, dead)
}

// Review 1 K10 (dodatek 4 bod 20): with an installed crd its log and state/children may change, but what they gain
// is read: a line of a test-mode daemon, with this run's tag or with the pid of a process of this run, and a record
// of such a process, fail; the live daemon's own lines (stats, rpc, a foreign pid) do not.
func TestCanaryReadsWhatTheLiveDaemonWrote(t *testing.T) {
	r := NewRoot(t)
	home := r.Home
	crd := filepath.Join(home, ".claude-remote", "crd")
	appendTo := func(rel, s string) {
		t.Helper()
		p := filepath.Join(crd, rel)
		if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
			t.Fatal(err)
		}
		f, err := os.OpenFile(p, os.O_WRONLY|os.O_CREATE|os.O_APPEND, 0o600)
		if err != nil {
			t.Fatal(err)
		}
		_, werr := f.WriteString(s)
		if cerr := f.Close(); werr != nil || cerr != nil {
			t.Fatal(werr, cerr)
		}
	}
	check := func(name string, b liveFiles, want string) {
		t.Helper()
		got := strings.Join(compareLive(b, takeLive(home), tag), "\n")
		if want == "" && got != "" || want != "" && !strings.Contains(got, want) {
			t.Fatalf("%s: diffs %q, want %q", name, got, want)
		}
	}
	appendTo("bin/crd", "binary")
	appendTo("crd.log", "ts=1 ev=start ep=a feats=ev test=false pid=1\n")
	appendTo("state/children", "crd-children 1\nboot b\n")
	child := Command(t, nil, "sleep", "30") // a process of this run
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { Signal(t, child.Process.Pid, 9); _ = child.Wait() }()
	ours, foreign := strconv.Itoa(child.Process.Pid), strconv.Itoa(os.Getppid())
	b := takeLive(home)
	appendTo("crd.log", "ts=2 ev=crd stats conns=1 devs=1 rss_kb=1 up_s=9\nts=3 ev=rpc conn=c-1 id=1 tag=health rc=0\n"+
		"ts=4 ev=CRITICAL signal-refused=no-marker pid="+foreign+" sig=15\n")
	appendTo("state/children", foreign+" "+foreign+" 1 0123456789abcdef\n")
	check("the live daemon at work", b, "")
	for _, x := range []struct{ name, line string }{
		{"test-mode daemon", "ts=5 ev=start ep=b feats=ev test=true pid=77\n"},
		{"pid of this run", "ts=5 ev=second-instance lock=/x test=false pid=" + ours + "\n"},
		{"tag of this run", "ts=5 ev=x note=" + tag + "\n"},
	} {
		b = takeLive(home)
		appendTo("crd.log", x.line)
		check(x.name, b, "live crd.log got a line of this run")
	}
	b = takeLive(home)
	appendTo("state/children", ours+" "+ours+" 1 0123456789abcdef\n")
	check("record of this run", b, "live state/children got a record of this run: "+ours)
	// the log cut during the run: the old log's tail lives on in crd.log.cut
	b = takeLive(home)
	if err := os.Rename(filepath.Join(crd, "crd.log"), filepath.Join(crd, "crd.log.cut")); err != nil {
		t.Fatal(err)
	}
	appendTo("crd.log.cut", "ts=6 ev=start ep=c feats=ev test=true pid=78\n")
	appendTo("crd.log", "ts=7 ev=crd stats conns=0 devs=0 rss_kb=1 up_s=1\n")
	check("cut log", b, "test=true pid=78")
	// a process the sweep killed is still this run's
	cmd := Command(t, nil, "true")
	if err := cmd.Run(); err != nil {
		t.Fatal(err)
	}
	swept[cmd.Process.Pid] = true
	defer delete(swept, cmd.Process.Pid)
	b = takeLive(home)
	appendTo("crd.log", "ts=8 ev=reap-gone pid="+strconv.Itoa(cmd.Process.Pid)+" sig=15\n")
	check("swept pid", b, "live crd.log got a line of this run")
}

// victimEnv names the file the victim run writes "<pid> <tag> <root>" to once its processes are up.
const victimEnv = "TESTENV_GUARD_VICTIM"

// TestGuardVictim is not a test of its own: a nested run that leaves behind what a killed run left on the box (a private
// tmux server with a pane, a daemon in its own session without Pdeathsig, a child of Command) and waits to be killed.
func TestGuardVictim(t *testing.T) {
	out := os.Getenv(victimEnv)
	if out == "" {
		t.Skip("the nested run of TestGuard*")
	}
	sock := filepath.Join(NewRoot(t).Dir, "s")
	StartTmux(t, sock, "a")
	if TmuxPid(t, sock) == 0 {
		t.Fatal("no private tmux")
	}
	daemon := Command(t, nil, "sleep", "600")
	daemon.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	for _, c := range []*exec.Cmd{daemon, Command(t, nil, "sleep", "600")} {
		if err := c.Start(); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(out+".new", []byte(fmt.Sprintf("%d %s %s", os.Getpid(), Tag(), PkgRoot())), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(out+".new", out); err != nil {
		t.Fatal(err)
	}
	time.Sleep(2 * time.Minute)
}

type victim struct {
	pid       int
	tag, root string
}

// left lists the live processes of the victim's run: the test process, those with its tag, and its guard.
func (v victim) left() []string {
	var out []string
	ents, _ := os.ReadDir("/proc")
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil {
			continue
		}
		st, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
		if err != nil || procState(st) == 'Z' {
			continue
		}
		env, _ := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
		if pid == v.pid || bytes.Contains(env, []byte("CRD_TEST_TAG="+v.tag)) || bytes.Contains(env, []byte(guardEnv+"=guard "+v.tag)) {
			cmdline, _ := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
			out = append(out, fmt.Sprintf("%d %q", pid, cmdline))
		}
	}
	return out
}

// startVictim starts the nested run through start and returns once all its processes are up.
func startVictim(t *testing.T, start func(env []string, exe string, args ...string) *exec.Cmd) (*exec.Cmd, victim) {
	t.Helper()
	RequireTmux(t)
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(NewRoot(t).Dir, "victim")
	cmd := start([]string{victimEnv + "=" + file}, exe, "-test.run=^TestGuardVictim$", "-test.timeout=3m")
	var out bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &out
	cmd.WaitDelay = time.Second // the shell's orphan holds the pipe
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	var v victim
	for deadline := time.Now().Add(time.Minute); ; time.Sleep(20 * time.Millisecond) {
		if b, err := os.ReadFile(file); err == nil {
			if _, err := fmt.Sscan(string(b), &v.pid, &v.tag, &v.root); err != nil {
				t.Fatal(err)
			}
			break
		}
		if time.Now().After(deadline) {
			Signal(t, cmd.Process.Pid, syscall.SIGKILL)
			_ = cmd.Wait()
			t.Fatalf("the victim run is not up: %s", out.String())
		}
	}
	t.Cleanup(func() { // only when the guard failed: nothing of the victim may outlive this test
		was := tag
		tag = v.tag
		sweep()
		tag = was
	})
	// test process, tmux server, pane, daemon, child, guard
	if l := v.left(); len(l) < 6 {
		t.Fatalf("the victim run has %d processes, want at least 6: %s", len(l), strings.Join(l, "; "))
	}
	return cmd, v
}

func (v victim) wantGone(t *testing.T, killed time.Time) {
	t.Helper()
	for {
		l := v.left()
		_, err := os.Lstat(v.root)
		if len(l) == 0 && os.IsNotExist(err) {
			t.Logf("gone %v after the kill", time.Since(killed).Round(time.Millisecond))
			return
		}
		if time.Since(killed) > 5*time.Second {
			t.Fatalf("5 s after the kill: root %v, processes %s", err, strings.Join(l, "; "))
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// A run killed by SIGKILL (its pid alone) leaves no private tmux, daemon, child, guard or root behind.
func TestGuardCleansUpAfterAKilledRun(t *testing.T) {
	cmd, v := startVictim(t, func(env []string, exe string, args ...string) *exec.Cmd { return Command(t, env, exe, args...) })
	if cmd.Process.Pid != v.pid {
		t.Fatalf("victim pid %d, started %d", v.pid, cmd.Process.Pid)
	}
	killed := time.Now()
	Signal(t, cmd.Process.Pid, syscall.SIGKILL)
	_ = cmd.Wait()
	v.wantGone(t, killed)
}

// The same when the process that started the run is killed (`go test`, a shell): the test binary ends too.
func TestGuardEndsARunWhoseParentWasKilled(t *testing.T) {
	cmd, v := startVictim(t, func(env []string, exe string, args ...string) *exec.Cmd {
		return Command(t, env, "sh", append([]string{"-c", `"$0" "$@"; exit $?`, exe}, args...)...)
	})
	if cmd.Process.Pid == v.pid {
		t.Fatal("the shell is not between the test and the victim")
	}
	killed := time.Now()
	Signal(t, cmd.Process.Pid, syscall.SIGKILL)
	_ = cmd.Wait()
	v.wantGone(t, killed)
}
