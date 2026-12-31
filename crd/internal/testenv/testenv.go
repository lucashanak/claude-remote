// Package testenv is the Go test harness for crd (spec §8.4.5, CLAUDE.md Traps). Every test package that starts
// a process calls Main from its TestMain (crdlint fails CI otherwise). Main prepares the environment of the test
// process itself before anything runs: a private root, HOME/TMUX_TMPDIR/XDG_RUNTIME_DIR under it, the repo's tmux
// shim first on PATH, and no TMUX, TMUX_PANE, CLAUDE*, systemd or D-Bus variables. Children inherit exactly that.
// After the tests it sweeps processes carrying this run's tag, walks the root for links that leave it, removes the
// root without following links, and compares a read-only canary of the live box (never a connect, never tmux).
// A run that is killed is cleaned up by its guard process (startGuard).
//
// Only _test.go files may import this package (crdlint): the tmux and signal helpers below never reach the crd
// binary.
package testenv

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"io/fs"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

// Options select the optional parts of Main.
type Options struct {
	// TmuxLock takes ~/.cache/crit-integration.lock (path from the real home, computed before HOME is redirected)
	// in-process with flock(2), like the Kotlin integration tests. A flock(1) wrapper would be killed by the old ET
	// bootstrap after 30 s (EtServerInstallScriptTest.kt).
	TmuxLock bool
}

var (
	pkgRoot  string // private root of this test binary
	realHome string // the user's home from /etc/passwd, for the canary and the lock only
	tag      string // CRD_TEST_TAG of this run
	shimDir  string
	repoRoot string
)

// stripped are removed from the test process before anything runs (D-H2).
var stripped = []string{"TMUX", "TMUX_PANE", "NOTIFY_SOCKET", "INVOCATION_ID", "SYSTEMD_EXEC_PID", "WATCHDOG_USEC",
	"WATCHDOG_PID", "LISTEN_FDS", "LISTEN_PID", "LISTEN_FDNAMES", "JOURNAL_STREAM", "DBUS_SESSION_BUS_ADDRESS",
	"XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME", "CRD_TEST_ROOT", "TMUX_TMPDIR"}

// Main runs the tests of one package inside the harness and exits.
func Main(m *testing.M, o Options) {
	os.Exit(run(m.Run, o))
}

// homeOf is replaced only by this package's own test.
var homeOf = passwdHome

func run(tests func() int, o Options) int {
	var err error
	if realHome, err = homeOf(); err != nil {
		fmt.Fprintln(os.Stderr, "testenv:", err)
		return 2
	}
	if repoRoot, err = findRepoRoot(); err != nil {
		fmt.Fprintln(os.Stderr, "testenv:", err)
		return 2
	}
	shimDir = filepath.Join(repoRoot, "scripts", "test-shims")
	if err := prepare(); err != nil {
		fmt.Fprintln(os.Stderr, "testenv: refusing to run:", err)
		return 2
	}
	guard, err := startGuard()
	if err != nil {
		fmt.Fprintln(os.Stderr, "testenv: refusing to run: guard:", err)
		return 2
	}
	defer guard.Close()
	go watchParent()
	if o.TmuxLock {
		f, err := os.OpenFile(filepath.Join(realHome, ".cache", "crit-integration.lock"), os.O_RDWR|os.O_CREATE, 0o644)
		if err != nil {
			fmt.Fprintln(os.Stderr, "testenv: lock:", err)
			return 2
		}
		defer f.Close()
		if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX); err != nil {
			fmt.Fprintln(os.Stderr, "testenv: flock:", err)
			return 2
		}
	}
	// Only now: the wait for the lock can take an hour, and what others do on the box meanwhile is not the tests' doing.
	canaryBefore := takeCanary()
	code := tests()
	if orphans := sweep(); len(orphans) > 0 {
		fmt.Fprintf(os.Stderr, "testenv: FAIL: %d orphan process(es) of this run killed: %s\n", len(orphans), strings.Join(orphans, "; "))
		code = 1
	}
	if bad := walkLinks(pkgRoot); len(bad) > 0 {
		fmt.Fprintln(os.Stderr, "testenv: FAIL: links leaving the test root:", strings.Join(bad, ", "))
		code = 1
	}
	if err := SafeRemoveAll(pkgRoot); err != nil {
		fmt.Fprintln(os.Stderr, "testenv: removing the test root:", err)
		code = 1
	}
	if diffs := canaryBefore.compare(takeCanary()); len(diffs) > 0 {
		fmt.Fprintln(os.Stderr, "testenv: CANARY FAIL:\n  "+strings.Join(diffs, "\n  "))
		code = 1
	}
	return code
}

// A run that is killed (SIGKILL, a `go test -timeout` panic, os.Exit in a test) never reaches the cleanup in run.
// Pdeathsig of Command covers only direct children: private tmux servers, daemons an installer starts and the panes
// lived on for hours. So every run has a guard, a second process of the same binary in its own session and without
// a link to the run by parent pid, so that killing the run's group or process tree does not reach it. It holds the
// read end of a pipe whose only write end is in the test process, and does the sweep when that process is gone.

// guardEnv is "<stage> <tag> <root>". Only the guard has it, and it has no CRD_TEST_TAG: Orphans does not count it.
const guardEnv = "CRD_TEST_GUARD"

const (
	guardQuiet = 3 // passes in a row that found nothing (a child between fork and exec does not show its tag yet)
	guardMax   = 4 * time.Second
)

// startPpid is read before anything else runs: watchParent compares with it.
var startPpid = os.Getppid()

// init, not Main: some TestMains do other things first, and the guard must be nothing but the guard.
func init() {
	if v := os.Getenv(guardEnv); v != "" {
		guardMain(v)
		os.Exit(0)
	}
}

// noT lets Command, the only place that builds a child, serve code that runs outside a test.
type noT struct{ testing.TB }

func (noT) Helper() {}

func guardCmd(stage string, stdin *os.File) *exec.Cmd {
	env := []string{"HOME=" + filepath.Join(pkgRoot, "h"), "TMUX_TMPDIR=" + filepath.Join(pkgRoot, "t"),
		guardEnv + "=" + stage + " " + tag + " " + pkgRoot}
	cmd := Command(noT{}, env, "/proc/self/exe")
	cmd.Args, cmd.Env, cmd.Dir, cmd.Stdin = []string{"crd-test-guard"}, env, "/", stdin
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	return cmd
}

// startGuard returns the write end that keeps the guard waiting; the end of this process closes it.
func startGuard() (*os.File, error) {
	r, w, err := os.Pipe() // close-on-exec: no child keeps the write end
	if err != nil {
		return nil, err
	}
	defer r.Close()
	if err := guardCmd("detach", r).Run(); err != nil {
		w.Close()
		return nil, err
	}
	return w, nil
}

func guardMain(v string) {
	f := strings.SplitN(v, " ", 3)
	if len(f) != 3 || f[1] == "" || f[2] == "" {
		os.Exit(2)
	}
	tag, pkgRoot = f[1], f[2]
	if f[0] == "detach" {
		if err := guardCmd("guard", os.Stdin).Start(); err != nil {
			os.Exit(1)
		}
		return
	}
	_, _ = os.Stdin.Read(make([]byte, 1)) // nobody writes: it returns when the test process is gone
	deadline := time.Now().Add(guardMax)
	for quiet := 0; quiet < guardQuiet && time.Now().Before(deadline); time.Sleep(50 * time.Millisecond) {
		if len(sweep()) > 0 {
			quiet = 0
		} else {
			quiet++
		}
	}
	_ = SafeRemoveAll(pkgRoot)
}

// watchParent ends the run when the process that started it (`go test`, a shell) is gone: nobody reads its result,
// and a test binary started by hand has no -timeout. The guard cleans up.
func watchParent() {
	for os.Getppid() == startPpid {
		time.Sleep(200 * time.Millisecond)
	}
	go fmt.Fprintln(os.Stderr, "testenv: the process that started this run is gone: ending it") // may block on a full pipe
	time.Sleep(100 * time.Millisecond)
	os.Exit(2)
}

func prepare() error {
	uid := os.Getuid()
	base := os.Getenv("GOTMPDIR")
	if base == "" || len(base) > 40 {
		base = fmt.Sprintf("/tmp/crdt-%d", uid)
	}
	if err := CheckBase(base, realHome, uid); err != nil {
		return err
	}
	if err := os.Mkdir(base, 0o700); err != nil && !os.IsExist(err) {
		return err
	}
	st, err := os.Lstat(base)
	if err != nil {
		return err
	}
	sys := st.Sys().(*syscall.Stat_t)
	if st.Mode()&fs.ModeSymlink != 0 || !st.IsDir() || int(sys.Uid) != uid || st.Mode().Perm() != 0o700 {
		return fmt.Errorf("test base %s is not a private directory of uid %d", base, uid)
	}
	if pkgRoot, err = os.MkdirTemp(base, "c"); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(pkgRoot, ".crd-test-root"), nil, 0o600); err != nil {
		return err
	}
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return err
	}
	tag = hex.EncodeToString(b)
	for _, k := range stripped {
		os.Unsetenv(k)
	}
	for _, kv := range os.Environ() {
		if k, _, _ := strings.Cut(kv, "="); strings.HasPrefix(k, "CLAUDE") {
			os.Unsetenv(k)
		}
	}
	home := filepath.Join(pkgRoot, "h")
	tmuxTmp := filepath.Join(pkgRoot, "t")
	xdg := filepath.Join(pkgRoot, "x")
	for _, d := range []string{home, tmuxTmp, xdg} {
		if err := os.Mkdir(d, 0o700); err != nil {
			return err
		}
	}
	set := map[string]string{"HOME": home, "TMUX_TMPDIR": tmuxTmp, "XDG_RUNTIME_DIR": xdg, "LC_ALL": "C.UTF-8",
		"PATH": shimDir + ":" + os.Getenv("PATH"), "CRD_TEST_TAG": tag}
	for k, v := range set {
		os.Setenv(k, v)
	}
	// Only now the checks of spec §8.4.5.
	tt := os.Getenv("TMUX_TMPDIR")
	rt, err := filepath.EvalSymlinks(tt)
	if tt == "" || err != nil || rt == "/tmp" || rt == filepath.Clean(realTmp()) {
		return fmt.Errorf("TMUX_TMPDIR %q is unset or /tmp", tt)
	}
	if !Under(os.Getenv("HOME"), pkgRoot) || !Under(rt, pkgRoot) {
		return fmt.Errorf("HOME or TMUX_TMPDIR not under the test root %s", pkgRoot)
	}
	if lp, err := exec.LookPath("tmux"); err == nil && filepath.Dir(lp) != shimDir {
		return fmt.Errorf("tmux on PATH is %s, not the shim", lp)
	}
	return nil
}

// CheckBase refuses a test base (GOTMPDIR) inside the live tmux directory or the app's live trees (review A-F15):
// test roots and private tmux sockets never sit next to the live ones, whatever GOTMPDIR says.
func CheckBase(base, realHome string, uid int) error {
	live := []string{fmt.Sprintf("/tmp/tmux-%d", uid), filepath.Join(realTmp(), fmt.Sprintf("tmux-%d", uid)),
		filepath.Join(realHome, ".claude-remote"), filepath.Join(realHome, ".cache", "claude-remote"),
		filepath.Join(realHome, ".claude")}
	rb, err := evalExisting(base)
	if err != nil {
		return fmt.Errorf("test base %s: %v", base, err)
	}
	for _, l := range live {
		rl, err := evalExisting(l)
		if err != nil {
			rl = filepath.Clean(l)
		}
		if rel, err := filepath.Rel(rl, rb); err == nil && (rel == "." || (rel != ".." && !strings.HasPrefix(rel, "../"))) {
			return fmt.Errorf("test base %s lies in the live directory %s", base, l)
		}
	}
	return nil
}

func realTmp() string {
	if r, err := filepath.EvalSymlinks("/tmp"); err == nil {
		return r
	}
	return "/tmp"
}

// Under reports whether p lies strictly below dir after resolving symlinks of both, compared by path component.
func Under(p, dir string) bool {
	rp, err1 := evalExisting(p)
	rd, err2 := filepath.EvalSymlinks(dir)
	if err1 != nil || err2 != nil {
		return false
	}
	rel, err := filepath.Rel(rd, rp)
	return err == nil && rel != "." && rel != ".." && !strings.HasPrefix(rel, "../") && !filepath.IsAbs(rel)
}

// evalExisting resolves the longest existing prefix of p and appends the rest.
func evalExisting(p string) (string, error) {
	p = filepath.Clean(p)
	rest := ""
	for {
		r, err := filepath.EvalSymlinks(p)
		if err == nil {
			return filepath.Join(r, rest), nil
		}
		parent := filepath.Dir(p)
		if parent == p {
			return "", err
		}
		rest = filepath.Join(filepath.Base(p), rest)
		p = parent
	}
}

func passwdHome() (string, error) {
	f, err := os.Open("/etc/passwd")
	if err != nil {
		return "", err
	}
	defer f.Close()
	uid := strconv.Itoa(os.Getuid())
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		p := strings.Split(sc.Text(), ":")
		if len(p) >= 6 && p[2] == uid {
			return p[5], nil
		}
	}
	return "", fmt.Errorf("uid %s not in /etc/passwd", uid)
}

func findRepoRoot() (string, error) {
	d, err := os.Getwd()
	if err != nil {
		return "", err
	}
	for {
		if st, err := os.Stat(filepath.Join(d, "scripts", "test-shims", "tmux")); err == nil && st.Mode()&0o111 != 0 {
			return d, nil
		}
		parent := filepath.Dir(d)
		if parent == d {
			return "", fmt.Errorf("repo root with scripts/test-shims/tmux not found above the package")
		}
		d = parent
	}
}

// PkgRoot is the private root of this test binary.
func PkgRoot() string { return pkgRoot }

// RepoRoot is the checkout root (for reading Kotlin sources and the golden vectors).
func RepoRoot() string { return repoRoot }

// Tag is CRD_TEST_TAG of this run.
func Tag() string { return tag }

// Root is a per-test private root: its own marker, HOME, TMUX_TMPDIR and legacy tmp dir, short enough for sun_path.
type Root struct {
	Dir, Home, TmuxTmp, Tmp string
}

// NewRoot makes a fresh root under the package root (D-H11); nothing is shared between tests.
func NewRoot(t testing.TB) *Root {
	t.Helper()
	d, err := os.MkdirTemp(pkgRoot, "r")
	if err != nil {
		t.Fatal(err)
	}
	r := &Root{Dir: d, Home: filepath.Join(d, "h"), TmuxTmp: filepath.Join(d, "t"), Tmp: filepath.Join(d, "tmp")}
	for _, p := range []string{r.Home, r.TmuxTmp, r.Tmp} {
		if err := os.Mkdir(p, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(d, ".crd-test-root"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	if len(r.Sock()) > 100 || len(r.GuardedSocket()) > 100 {
		t.Fatalf("test root %s too deep for sun_path", d)
	}
	return r
}

// Env is the environment that puts a crd child in test mode on this root.
func (r *Root) Env() []string {
	return []string{"CRD_TEST_ROOT=" + r.Dir, "HOME=" + r.Home, "TMUX_TMPDIR=" + r.TmuxTmp}
}

// Sock is crd's socket under this root's HOME.
func (r *Root) Sock() string {
	return filepath.Join(r.Home, ".claude-remote", "crd", "run", "crd.sock")
}

// GuardedSocket is the path the daemon's socket guard watches on this root.
func (r *Root) GuardedSocket() string {
	rt, err := filepath.EvalSymlinks(r.TmuxTmp)
	if err != nil {
		rt = r.TmuxTmp
	}
	return filepath.Join(rt, "tmux-"+strconv.Itoa(os.Getuid()), "default")
}

// Command is the only way tests start a child: inherited environment plus overrides, a process group of its own,
// SIGKILL when the test process dies. It panics when the child's HOME, TMUX_TMPDIR or TMUX would leave the root.
func Command(t testing.TB, env []string, name string, args ...string) *exec.Cmd {
	t.Helper()
	cmd := exec.Command(name, args...)
	cmd.Env = append(os.Environ(), env...)
	final := map[string]string{}
	for _, kv := range cmd.Env {
		k, v, _ := strings.Cut(kv, "=")
		final[k] = v
	}
	if !Under(final["HOME"], pkgRoot) || !Under(final["TMUX_TMPDIR"], pkgRoot) {
		panic(fmt.Sprintf("testenv: child HOME %q / TMUX_TMPDIR %q outside the test root", final["HOME"], final["TMUX_TMPDIR"]))
	}
	if v, ok := final["TMUX"]; ok {
		p, _, _ := strings.Cut(v, ",")
		if !Under(p, pkgRoot) {
			panic(fmt.Sprintf("testenv: child TMUX %q outside the test root", v))
		}
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true, Pdeathsig: syscall.SIGKILL}
	return cmd
}

// HasTmux reports a real tmux binary behind the shim. Without one a test skips with the reason, except under
// CRD_REQUIRE_TMUX=1 (CI), where a skip is a failure.
func RequireTmux(t testing.TB) {
	t.Helper()
	for _, d := range filepath.SplitList(os.Getenv("PATH")) {
		if d == shimDir || d == "" {
			continue
		}
		if st, err := os.Stat(filepath.Join(d, "tmux")); err == nil && !st.IsDir() && st.Mode()&0o111 != 0 {
			return
		}
	}
	if os.Getenv("CRD_REQUIRE_TMUX") == "1" {
		t.Fatal("no tmux binary on PATH and CRD_REQUIRE_TMUX=1")
	}
	t.Skip("no tmux binary on PATH (set CRD_REQUIRE_TMUX=1 to make this a failure)")
}

// Tmux runs `tmux -f /dev/null -S <sock> args...` for a socket under the test root (D-H24).
func Tmux(t testing.TB, sock string, args ...string) (string, error) {
	t.Helper()
	if !Under(sock, pkgRoot) {
		t.Fatalf("testenv: tmux socket %s outside the test root", sock)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cmd := Command(t, nil, "tmux", append([]string{"-f", "/dev/null", "-S", sock}, args...)...)
	var out bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &out
	if err := cmd.Start(); err != nil {
		return "", err
	}
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	select {
	case err := <-done:
		return out.String(), err
	case <-ctx.Done():
		Signal(t, cmd.Process.Pid, syscall.SIGKILL)
		<-done
		return out.String(), ctx.Err()
	}
}

// StartTmux starts a private tmux server on sock with one session per name, each running `sleep 3600` (never a
// shell), and registers its kill-server as a cleanup.
func StartTmux(t testing.TB, sock string, names ...string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(sock), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { KillTmux(t, sock) })
	for _, n := range names {
		if out, err := Tmux(t, sock, "new-session", "-d", "-s", n, "-x", "200", "-y", "50", "sleep 3600"); err != nil {
			t.Fatalf("private tmux new-session %s: %v %s", n, err, out)
		}
	}
}

// NewTmuxSession adds a session to a running private server.
func NewTmuxSession(t testing.TB, sock, name string) {
	t.Helper()
	if out, err := Tmux(t, sock, "new-session", "-d", "-s", name, "sleep 3600"); err != nil {
		t.Fatalf("private tmux new-session %s: %v %s", name, err, out)
	}
}

// NewTmuxSessionArgv0 adds a session whose pane runs `sleep 3600` under the given argv[0] (a hostile process name:
// long, with newlines, tabs or separators). The name reaches bash through a file under the test root, never as a
// shell word; the pane is still sleep, never an interactive shell (D-H24).
func NewTmuxSessionArgv0(t testing.TB, sock, name, argv0 string) {
	t.Helper()
	f, err := os.CreateTemp(filepath.Dir(sock), "argv0-")
	if err != nil {
		t.Fatal(err)
	}
	_, werr := f.WriteString(argv0)
	if cerr := f.Close(); werr != nil || cerr != nil {
		t.Fatal("argv0 file")
	}
	cmd := `exec bash -c 'exec -a "$(cat ` + f.Name() + `)" sleep 3600'`
	if out, err := Tmux(t, sock, "new-session", "-d", "-s", name, cmd); err != nil {
		t.Fatalf("private tmux new-session %s: %v %s", name, err, out)
	}
}

// NewTmuxGroupedSession adds the session name to the group of target on a running private server (`new-session -t`):
// it shares target's windows, so the same panes are listed under both names (spec §4.5 session groups).
func NewTmuxGroupedSession(t testing.TB, sock, name, target string) {
	t.Helper()
	if out, err := Tmux(t, sock, "new-session", "-d", "-s", name, "-t", "="+target); err != nil {
		t.Fatalf("private tmux new-session %s -t %s: %v %s", name, target, err, out)
	}
}

// FakeTmuxListing puts a fake tmux first on PATH (t.Setenv: never in a parallel test) for listings no real tmux
// prints, such as forged records: it answers -V with "tmux 3.5a" and prints the file dir/ls for list-sessions and
// dir/lp for list-panes, with every NONCE in it replaced by the nonce of the call's -F format (its part before the
// first ':'). It listens on guardedSock, so the socket guard sees a server there; nothing ever connects to it. The
// files are written with SetFakeListing; it returns dir (under r).
func FakeTmuxListing(t testing.TB, r *Root, guardedSock string) string {
	t.Helper()
	if !Under(r.Dir, pkgRoot) || !Under(guardedSock, pkgRoot) {
		t.Fatalf("testenv: fake tmux %s / socket %s outside the test root", r.Dir, guardedSock)
	}
	dir := filepath.Join(r.Dir, "fake")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	script := "#!/bin/sh\n[ \"$1\" = -V ] && { echo 'tmux 3.5a'; exit 0; }\n" +
		"v=; p=; f=\nfor a in \"$@\"; do case \"$a\" in list-sessions) v=ls;; list-panes) v=lp;; esac; [ \"$p\" = -F ] && f=\"$a\"; p=\"$a\"; done\n" +
		"[ -n \"$v\" ] || exit 1\n" +
		"sed \"s/NONCE/${f%%:*}/g\" '" + dir + "'/$v\n"
	if err := os.WriteFile(filepath.Join(dir, "tmux"), []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir+":"+os.Getenv("PATH"))
	if err := os.MkdirAll(filepath.Dir(guardedSock), 0o700); err != nil {
		t.Fatal(err)
	}
	ln, err := net.Listen("unix", guardedSock)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	return dir
}

// SetFakeListing writes the listing FakeTmuxListing prints for verb "ls" (list-sessions) or "lp" (list-panes), one
// record per line.
func SetFakeListing(t testing.TB, dir, verb string, lines ...string) {
	t.Helper()
	if verb != "ls" && verb != "lp" {
		t.Fatalf("testenv: fake listing %q is neither ls nor lp", verb)
	}
	if !Under(dir, pkgRoot) {
		t.Fatalf("testenv: fake listing dir %s outside the test root", dir)
	}
	if err := os.WriteFile(filepath.Join(dir, verb), []byte(strings.Join(lines, "\n")+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
}

// KillTmuxSession removes a session of a private server.
func KillTmuxSession(t testing.TB, sock, name string) {
	t.Helper()
	if out, err := Tmux(t, sock, "kill-session", "-t", "="+name); err != nil {
		t.Fatalf("private tmux kill-session %s: %v %s", name, err, out)
	}
}

// KillTmux stops a private server (by its socket, never by pid or name).
func KillTmux(t testing.TB, sock string) {
	t.Helper()
	_, _ = Tmux(t, sock, "kill-server")
}

// TmuxPid is the pid of the private server, asked through its own socket (D-H5), 0 when none answers.
func TmuxPid(t testing.TB, sock string) int {
	t.Helper()
	out, err := Tmux(t, sock, "display-message", "-p", "#{pid}")
	if err != nil {
		return 0
	}
	n, _ := strconv.Atoi(strings.TrimSpace(out))
	return n
}

// Signal sends sig to pid only when the process carries this run's tag or the test root in its command line (D-H5).
func Signal(t testing.TB, pid int, sig syscall.Signal) {
	t.Helper()
	// A child that has not exec'd yet still shows the parent's start-time environment: wait for it briefly.
	for i := 0; !ours(pid); i++ {
		if i == 50 {
			t.Fatalf("testenv: pid %d does not carry this run's tag; no signal sent", pid)
		}
		time.Sleep(20 * time.Millisecond)
	}
	_ = syscall.Kill(pid, sig)
}

func ours(pid int) bool {
	if pid <= 1 || pid == os.Getpid() {
		return false
	}
	env, err := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
	if err == nil && tag != "" && bytes.Contains(append([]byte{0}, env...), []byte("\x00CRD_TEST_TAG="+tag+"\x00")) {
		return true
	}
	cmdline, err := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
	return err == nil && pkgRoot != "" && bytes.Contains(cmdline, []byte(pkgRoot))
}

// sweep kills every process of this uid that carries this run's tag and reports them (D-H6).
func sweep() []string {
	var found []string
	ents, _ := os.ReadDir("/proc")
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid == os.Getpid() {
			continue
		}
		env, err := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
		if err != nil || !bytes.Contains(append([]byte{0}, env...), []byte("\x00CRD_TEST_TAG="+tag+"\x00")) {
			continue
		}
		cmdline, _ := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
		found = append(found, fmt.Sprintf("%d %s", pid, strings.ReplaceAll(string(cmdline), "\x00", " ")))
		swept[pid] = true
		_ = syscall.Kill(pid, syscall.SIGKILL)
	}
	return found
}

// swept are the pids the sweep killed: the canary, which runs after it, still knows them as this run's (K10).
var swept = map[int]bool{}

// Orphans lists live processes with this run's tag except the ones in keep (for tests that check "no crd child").
func Orphans(keep ...int) []int {
	var out []int
	ents, _ := os.ReadDir("/proc")
next:
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid == os.Getpid() {
			continue
		}
		for _, k := range keep {
			if k == pid {
				continue next
			}
		}
		env, err := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
		if err == nil && bytes.Contains(append([]byte{0}, env...), []byte("\x00CRD_TEST_TAG="+tag+"\x00")) {
			if st, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid)); err == nil && procState(st) != 'Z' {
				out = append(out, pid)
			}
		}
	}
	return out
}

func procState(stat []byte) byte {
	i := bytes.LastIndexByte(stat, ')')
	if i < 0 || i+2 >= len(stat) {
		return 0
	}
	return stat[i+2]
}

// SafeRemoveAll removes path only when it lies under the package root (or is it) and no ancestor below the base is
// a symlink: Go's RemoveAll does not follow links inside the tree but opens every ancestor of the path through
// them (os/removeall_at.go), so a linked ancestor would make it delete outside (D-H10).
func SafeRemoveAll(path string) error {
	if pkgRoot == "" {
		return fmt.Errorf("no test root")
	}
	base := filepath.Dir(pkgRoot)
	clean := filepath.Clean(path)
	if clean != pkgRoot && !strings.HasPrefix(clean, pkgRoot+"/") {
		return fmt.Errorf("refusing to remove %s outside the test root", path)
	}
	rel, _ := filepath.Rel(base, filepath.Dir(clean))
	cur := base
	for _, c := range strings.Split(rel, "/") {
		if c == "." || c == "" {
			continue
		}
		cur = filepath.Join(cur, c)
		st, err := os.Lstat(cur)
		if err != nil {
			return err
		}
		if st.Mode()&fs.ModeSymlink != 0 {
			return fmt.Errorf("refusing to remove %s: ancestor %s is a link", path, cur)
		}
	}
	return os.RemoveAll(clean)
}

// SafeSymlink creates link -> target only when the target resolves under the package root (D-H10).
func SafeSymlink(t testing.TB, target, link string) {
	t.Helper()
	abs := target
	if !filepath.IsAbs(abs) {
		abs = filepath.Join(filepath.Dir(link), target)
	}
	if !Under(abs, pkgRoot) || !Under(link, pkgRoot) {
		t.Fatalf("testenv: link %s -> %s leaves the test root", link, target)
	}
	if err := os.Symlink(target, link); err != nil {
		t.Fatal(err)
	}
}

func walkLinks(root string) []string {
	var bad []string
	_ = filepath.WalkDir(root, func(p string, d fs.DirEntry, err error) error {
		if err != nil || d.Type()&fs.ModeSymlink == 0 {
			return nil
		}
		tgt, err := os.Readlink(p)
		if err != nil {
			return nil
		}
		if !filepath.IsAbs(tgt) {
			tgt = filepath.Join(filepath.Dir(p), tgt)
		}
		if r, err := evalExisting(tgt); err != nil || !(r == root || strings.HasPrefix(r, root+"/")) {
			bad = append(bad, p+" -> "+tgt)
		}
		return nil
	})
	return bad
}

// RecordingTmux writes a test-only `tmux` into dir that records every call (argv, and whether TMUX/TMUX_PANE
// reached it) in dir/calls, fails while dir/fail exists, blocks list-panes on the FIFO dir/hold while it exists,
// and otherwise execs the repo shim. It returns the PATH entry to put first (dodatek T4). A file dir/on-<word> is a
// shell snippet run before that when <word> is anywhere in the arguments (HookTmux).
func RecordingTmux(t testing.TB, dir string) string {
	t.Helper()
	if !Under(dir, pkgRoot) {
		t.Fatalf("testenv: recorder dir %s outside the test root", dir)
	}
	script := "#!/bin/sh\n" +
		"d='" + dir + "'\n" +
		"printf '%s\\n' \"$*\" >> \"$d/calls\"\n" +
		"[ -n \"${TMUX+x}\" ] && echo TMUX-SET >> \"$d/calls\"\n" +
		"[ -n \"${TMUX_PANE+x}\" ] && echo TMUX_PANE-SET >> \"$d/calls\"\n" +
		"[ -e \"$d/fail\" ] && exit 1\n" +
		"for h in \"$d\"/on-*; do case \"$*\" in *\"${h##*/on-}\"*) [ -f \"$h\" ] && . \"$h\" ;; esac; done\n" +
		"case \"$*\" in *list-panes*) [ -p \"$d/hold\" ] && read x < \"$d/hold\" ;; esac\n" +
		// the shim looks for the real binary on PATH: without the recorder's own dir, or it would find this script
		"PATH=${PATH#\"$d\":}; export PATH\n" +
		"exec '" + filepath.Join(shimDir, "tmux") + "' \"$@\"\n"
	if err := os.WriteFile(filepath.Join(dir, "tmux"), []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	return "PATH=" + dir + ":" + os.Getenv("PATH")
}

// TmuxCalls reads the recorder's log.
func TmuxCalls(dir string) []string {
	b, err := os.ReadFile(filepath.Join(dir, "calls"))
	if err != nil {
		return nil
	}
	s := strings.TrimRight(string(b), "\n")
	if s == "" {
		return nil
	}
	return strings.Split(s, "\n")
}

// HookTmux makes the recorder in dir (RecordingTmux) run snippet in every call that has word in its arguments (also in a
// command given to if-shell), before the real tmux: "sleep 3", "exit 1" or a changed "$@". $d is dir. An empty snippet takes the hook away.
func HookTmux(t testing.TB, dir, word, snippet string) {
	t.Helper()
	p := filepath.Join(dir, "on-"+word)
	if !Under(p, pkgRoot) {
		t.Fatalf("testenv: hook %s outside the test root", p)
	}
	if snippet == "" {
		if err := SafeRemoveAll(p); err != nil {
			t.Fatal(err)
		}
		return
	}
	if err := os.WriteFile(p+".new", []byte(snippet+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(p+".new", p); err != nil {
		t.Fatal(err)
	}
}

// TmuxConf runs configuration lines ("set -g mouse on") on the private server of sock.
func TmuxConf(t testing.TB, sock string, lines ...string) {
	t.Helper()
	f, err := os.CreateTemp(filepath.Dir(sock), "conf-")
	if err != nil {
		t.Fatal(err)
	}
	_, werr := f.WriteString(strings.Join(lines, "\n") + "\n")
	if cerr := f.Close(); werr != nil || cerr != nil {
		t.Fatal("conf file")
	}
	if out, err := Tmux(t, sock, "source-file", f.Name()); err != nil {
		t.Fatalf("private tmux source-file %q: %v %s", lines, err, out)
	}
}

// FreePTYs is how many PTYs the host has left: max= of the /dev/pts mount (the sysctl knows only the kernel's limit)
// less the numbered entries there; ok=false when the mount names no limit.
func FreePTYs() (free int, ok bool) {
	b, _ := os.ReadFile("/proc/self/mountinfo")
	limit := 0
	for _, l := range strings.Split(string(b), "\n") {
		f := strings.Fields(l)
		if len(f) < 5 || f[4] != "/dev/pts" {
			continue
		}
		for _, o := range strings.Split(f[len(f)-1], ",") {
			if v, has := strings.CutPrefix(o, "max="); has {
				limit, _ = strconv.Atoi(v)
			}
		}
	}
	ents, err := os.ReadDir("/dev/pts")
	if limit == 0 || err != nil {
		return 0, false
	}
	for _, e := range ents {
		if _, err := strconv.Atoi(e.Name()); err == nil {
			limit--
		}
	}
	return limit, true
}

// MaxOwnPTYs is the most PTYs one test may hold on the shared box.
const MaxOwnPTYs = 300

// NeedPTYs fails the test when its n PTYs would leave the host under 200 free ones, or n is over MaxOwnPTYs: the
// terminals of the live box come from the same pool (B7: a spike took all 1026).
func NeedPTYs(t testing.TB, n int) {
	t.Helper()
	if n > MaxOwnPTYs {
		t.Fatalf("testenv: %d PTYs wanted, a test may hold %d", n, MaxOwnPTYs)
	}
	if free, ok := FreePTYs(); ok && free-n < 200 {
		t.Fatalf("málo PTY: %d free on the host, the test needs %d and leaves at least 200", free, n)
	}
}
