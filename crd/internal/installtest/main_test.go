package installtest

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The launcher and the end line of shared/…/StdinScript.kt, byte for byte: the script runs here exactly as the
// app sends it (body on stdin, the four variables on its first line, the marker printed by the launcher).
const (
	stdinEnd = "# claude-remote-stdin-end"
	launcher = `s=$(cat); case "$s" in *"` + stdinEnd + `") ( eval "$s" ) </dev/null; r=$?; echo; echo __CR_END__$r; exit $r;; *) echo __CR_TRUNCATED__; exit 97;; esac`
)

// The fake crd binaries are copies of this test binary with a trailer; TestMain runs them as the fake.
const trailerTag = "\n#crd-install-fake "

func TestMain(m *testing.M) {
	if fakeMain() {
		return
	}
	testenv.Main(m, testenv.Options{})
}

// fakeMain is the fake crd when this executable carries a trailer: `version` ("crd <ver>", the crd semver; with
// vout=legacy the B1a form "crd 0.1.0 app <ver>"), `selftest`, `serve` as the trailer says (serve holds
// state/crd.lock like crd and exits 0 when another instance holds it). Every call is appended to $HOME/fake-runs.
func fakeMain() bool {
	exe, err := os.Executable()
	if err != nil {
		return false
	}
	f, err := os.Open(exe)
	if err != nil {
		return false
	}
	st, err := f.Stat()
	if err != nil || st.Size() < 512 {
		f.Close()
		return false
	}
	tail := make([]byte, 512)
	_, err = f.ReadAt(tail, st.Size()-512)
	f.Close()
	if err != nil {
		return false
	}
	i := bytes.LastIndex(tail, []byte(trailerTag))
	if i < 0 {
		return false
	}
	opts := map[string]string{}
	for _, kv := range strings.Fields(string(tail[i+len(trailerTag):])) {
		k, v, _ := strings.Cut(kv, "=")
		opts[k] = v
	}
	mode := ""
	if len(os.Args) > 1 {
		mode = os.Args[1]
	}
	home := os.Getenv("HOME")
	if r, err := os.OpenFile(filepath.Join(home, "fake-runs"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600); err == nil {
		fmt.Fprintf(r, "%s %s %d\n", opts["ver"], mode, os.Getpid())
		r.Close()
	}
	switch mode {
	case "version":
		v := opts["ver"]
		if opts["version"] != "" {
			v = opts["version"]
		}
		if opts["vout"] == "legacy" {
			fmt.Printf("crd 0.1.0 app %s\n", v)
		} else {
			fmt.Printf("crd %s\n", v)
		}
		os.Exit(0)
	case "selftest":
		if opts["selftest"] == "fail" {
			os.Exit(1)
		}
		os.Exit(0)
	case "serve":
		switch opts["serve"] {
		case "crash":
			os.Exit(1)
		case "crash-later":
			time.Sleep(1200 * time.Millisecond)
			os.Exit(1)
		}
		dir := filepath.Join(home, ".claude-remote", "crd", "state")
		_ = os.MkdirAll(dir, 0o700)
		l, err := os.OpenFile(filepath.Join(dir, "crd.lock"), os.O_RDWR|os.O_CREATE, 0o600)
		if err != nil {
			os.Exit(1)
		}
		if syscall.Flock(int(l.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
			os.Exit(0) // second instance, like crd (server.go)
		}
		for {
			time.Sleep(time.Hour)
		}
	}
	os.Exit(2)
	return true
}

var (
	selfOnce sync.Once
	selfExe  []byte
	selfErr  error
)

// box is one private HOME with the test doubles first on PATH.
type box struct {
	t                                    *testing.T
	root                                 *testenv.Root
	home, shims, state, curl, trace, bin string
	script                               string
	extraEnv                             []string
	shell                                string // runs the launcher; "" = bash
	unguarded                            bool   // no CRD_TEST_ROOT (only the test of the default runtime directory)
}

func scriptPath(t testing.TB) string {
	return filepath.Join(testenv.RepoRoot(), "crd", "install", "crd-install.sh")
}

func readScript(t testing.TB) string {
	b, err := os.ReadFile(scriptPath(t))
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func templatePath() string {
	return filepath.Join(testenv.RepoRoot(), "crd", "install", "claude-remote-crd.service")
}

func newBox(t *testing.T) *box {
	t.Helper()
	r := testenv.NewRoot(t)
	b := &box{t: t, root: r, home: r.Home, shims: filepath.Join(r.Dir, "shims"), state: filepath.Join(r.Dir, "st"),
		curl: filepath.Join(r.Dir, "srv"), trace: filepath.Join(r.Dir, "tr"),
		bin: filepath.Join(r.Home, ".claude-remote", "crd", "bin"), script: readScript(t)}
	for _, d := range []string{b.shims, b.state, b.curl, b.trace, b.xdg()} {
		if err := os.Mkdir(d, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	td := filepath.Join(testenv.RepoRoot(), "crd", "internal", "installtest", "testdata")
	for name, src := range map[string]string{"systemctl": "systemctl", "curl": "curl", "ln": "wrap", "mv": "wrap", "trace.sh": "trace.sh"} {
		data, err := os.ReadFile(filepath.Join(td, src))
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(b.shims, name), data, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	t.Cleanup(b.cleanup)
	return b
}

// cleanup stops every main process the systemctl double started (verified as this run's by testenv), then
// removes the root.
func (b *box) cleanup() {
	for _, pid := range b.spawned() {
		if alive(pid) {
			testenv.Signal(b.t, pid, syscall.SIGKILL)
		}
	}
	for _, pid := range b.spawned() {
		for i := 0; i < 200 && alive(pid); i++ {
			time.Sleep(10 * time.Millisecond)
		}
		if alive(pid) {
			b.t.Errorf("main process %d still alive after SIGKILL", pid)
		}
	}
	if err := testenv.SafeRemoveAll(b.root.Dir); err != nil {
		b.t.Errorf("removing the test root: %v", err)
	}
}

func alive(pid int) bool {
	st, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	if err != nil {
		return false
	}
	i := bytes.LastIndexByte(st, ')')
	return i > 0 && i+2 < len(st) && st[i+2] != 'Z'
}

func (b *box) spawned() []int {
	var out []int
	for _, l := range b.lines(filepath.Join(b.state, "spawned")) {
		if n, err := strconv.Atoi(l); err == nil {
			out = append(out, n)
		}
	}
	return out
}

func (b *box) lines(p string) []string {
	data, err := os.ReadFile(p)
	if err != nil {
		return nil
	}
	s := strings.TrimRight(string(data), "\n")
	if s == "" {
		return nil
	}
	return strings.Split(s, "\n")
}

// fake writes the "release asset" crd-<ver> into the curl double's directory and returns its SHA-256.
// opts: selftest=fail, serve=crash|crash-later, version=<what `version` prints instead of ver>, vout=legacy.
func (b *box) fake(ver string, opts ...string) string {
	b.t.Helper()
	data := fakeBytes(b.t, ver, opts...)
	if err := os.WriteFile(filepath.Join(b.curl, "crd-"+ver), data, 0o644); err != nil {
		b.t.Fatal(err)
	}
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func fakeBytes(t testing.TB, ver string, opts ...string) []byte {
	selfOnce.Do(func() {
		exe, err := os.Executable()
		if err == nil {
			selfExe, err = os.ReadFile(exe)
		}
		selfErr = err
	})
	if selfErr != nil {
		t.Fatal(selfErr)
	}
	tr := trailerTag + "ver=" + ver + " " + strings.Join(opts, " ") + "\n"
	out := make([]byte, 0, len(selfExe)+len(tr))
	return append(append(out, selfExe...), tr...)
}

func url(ver string) string {
	return "https://example.invalid/releases/download/v" + ver + "/crd-" + ver
}

// result is one run of the installer as the app sees it.
type result struct {
	out    string
	tokens []string // the body's lines, without the marker
	marker bool     // __CR_END__<n> was the last line
	status int      // n of the marker
	exit   int
}

func (r result) has(tok string) bool {
	for _, t := range r.tokens {
		if t == tok {
			return true
		}
	}
	return false
}

func (r result) value(key string) string {
	for _, t := range r.tokens {
		if v, ok := strings.CutPrefix(t, key+"="); ok {
			return v
		}
	}
	return "<none>"
}

// head is the result token: the first of INSTALLED, UPGRADED, OK, NEWER, ROLLED_BACK, FAILED.
func (r result) head() string {
	for _, t := range r.tokens {
		for _, p := range []string{"CRD_INSTALLED", "CRD_UPGRADED", "CRD_OK", "CRD_NEWER", "CRD_ROLLED_BACK", "CRD_FAILED"} {
			if t == p || strings.HasPrefix(t, p+" ") {
				return t
			}
		}
	}
	return "<none>"
}

// q quotes a value for the body's first line the way a shell-quoting builder does (single quotes; an inner quote
// closes, escapes and reopens them).
func q(v string) string { return "'" + strings.ReplaceAll(v, "'", `'\''`) + "'" }

func line(mode, ver, sha, src string) string {
	return "CRD_MODE=" + q(mode) + " CRD_VER=" + q(ver) + " CRD_SHA=" + q(sha) + " CRD_SRC=" + q(src)
}

// xdg is the private runtime directory every run gets (KH-7: never the user's own /run/user/<uid>).
func (b *box) xdg() string { return filepath.Join(b.root.Dir, "xdg") }

func (b *box) env() []string {
	env := []string{"HOME=" + b.home, "PATH=" + b.shims + ":/usr/bin:/bin", "SHIM_STATE=" + b.state,
		"SHIM_LIB=" + filepath.Join(b.shims, "trace.sh"), "CURL_DIR=" + b.curl,
		"DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent", "XDG_RUNTIME_DIR=" + b.xdg()}
	if !b.unguarded {
		env = append(env, "CRD_TEST_ROOT="+b.root.Dir)
	}
	if _, err := os.Stat(filepath.Join(b.trace, "on")); err == nil {
		env = append(env, "TRACE_DIR="+b.trace)
	}
	return append(env, b.extraEnv...)
}

// guard: the systemctl on the installer's PATH is the test double, never the real one.
func (b *box) guard() {
	b.t.Helper()
	st, err := os.Stat(filepath.Join(b.shims, "systemctl"))
	if err != nil || st.Mode()&0o100 == 0 {
		b.t.Fatalf("systemctl test double missing in %s: %v", b.shims, err)
	}
}

func (b *box) install(mode, ver, sha, src string) result {
	b.t.Helper()
	return b.runLine(line(mode, ver, sha, src))
}

func (b *box) runLine(first string) result {
	b.t.Helper()
	return b.runStdin(first + "\n" + b.script + "\n" + stdinEnd + "\n")
}

// start runs the launcher with stdin as the exec's stdin; wait returns its exit code.
func (b *box) start(stdin string, stdout, stderr io.Writer) (wait func() int) {
	b.t.Helper()
	b.guard()
	sh := b.shell
	if sh == "" {
		sh = "bash"
	}
	cmd := testenv.Command(b.t, b.env(), sh, "-c", launcher)
	cmd.Dir = b.home
	cmd.Stdin = strings.NewReader(stdin)
	cmd.Stdout = stdout
	cmd.Stderr = stderr
	if err := cmd.Start(); err != nil {
		b.t.Fatal(err)
	}
	return func() int {
		_ = cmd.Wait()
		return cmd.ProcessState.ExitCode()
	}
}

func (b *box) runStdin(stdin string) result {
	b.t.Helper()
	var out, errb bytes.Buffer
	exit := b.start(stdin, &out, &errb)()
	r := result{out: out.String(), exit: exit}
	ls := strings.Split(strings.TrimRight(r.out, "\n"), "\n")
	if n := len(ls); n > 0 {
		if v, ok := strings.CutPrefix(ls[n-1], "__CR_END__"); ok {
			r.marker = true
			r.status, _ = strconv.Atoi(v)
			ls = ls[:n-1]
		}
	}
	for _, l := range ls {
		if l != "" {
			r.tokens = append(r.tokens, l)
		}
	}
	b.checkViolations()
	return r
}

func (b *box) checkViolations() {
	b.t.Helper()
	for _, p := range []string{filepath.Join(b.state, "violations"), filepath.Join(b.trace, "violations")} {
		if v := b.lines(p); len(v) > 0 {
			b.t.Fatalf("test double violations:\n%s", strings.Join(v, "\n"))
		}
	}
}

// calls are the systemctl calls so far (arguments after the program name).
func (b *box) calls() []string { return b.lines(filepath.Join(b.state, "calls")) }

func (b *box) link(name string) string {
	t, err := os.Readlink(filepath.Join(b.bin, name))
	if err != nil {
		return ""
	}
	return t
}

func (b *box) unitDir() string { return filepath.Join(b.home, ".config", "systemd", "user") }
func (b *box) wantsDir() string {
	return filepath.Join(b.unitDir(), "default.target.wants")
}

// wants: entry name -> target, for every entry of the wants directory.
func (b *box) wants() map[string]string {
	out := map[string]string{}
	ents, _ := os.ReadDir(b.wantsDir())
	for _, e := range ents {
		t, _ := os.Readlink(filepath.Join(b.wantsDir(), e.Name()))
		out[e.Name()] = t
	}
	return out
}

// unitState reads the systemctl double's model of a unit.
func (b *box) unitState(unit, key string) string {
	data, err := os.ReadFile(filepath.Join(b.state, "u", unit, key))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(data))
}

// runs is the binary the unit's main process runs now (from /proc, like the installer), "" when none.
func (b *box) runs(unit string) string {
	if b.unitState(unit, "active") != "active" {
		return ""
	}
	pid, _ := strconv.Atoi(b.unitState(unit, "pid"))
	if pid <= 0 || !alive(pid) {
		return ""
	}
	exe, err := os.Readlink(fmt.Sprintf("/proc/%d/exe", pid))
	if err != nil {
		return ""
	}
	return filepath.Base(exe)
}

// fakeRuns lists "ver mode" of every run of a fake binary.
func (b *box) fakeRuns() []string {
	var out []string
	for _, l := range b.lines(filepath.Join(b.home, "fake-runs")) {
		f := strings.Fields(l)
		if len(f) >= 2 {
			out = append(out, f[0]+" "+f[1])
		}
	}
	return out
}

// tree is every path under HOME except the fake's own log: type, mode and content hash or symlink target.
func (b *box) tree() map[string]string {
	out := map[string]string{}
	_ = filepath.WalkDir(b.home, func(p string, d fs.DirEntry, err error) error {
		if err != nil || p == b.home || filepath.Base(p) == "fake-runs" {
			return nil
		}
		rel, _ := filepath.Rel(b.home, p)
		info, err := os.Lstat(p)
		if err != nil {
			return nil
		}
		switch {
		case info.Mode()&fs.ModeSymlink != 0:
			t, _ := os.Readlink(p)
			out[rel] = "L " + t
		case info.IsDir():
			out[rel] = "D " + info.Mode().Perm().String()
		case !info.Mode().IsRegular(): // a FIFO is never opened (its open would block)
			out[rel] = "S " + info.Mode().String()
		default:
			data, _ := os.ReadFile(p)
			sum := sha256.Sum256(data)
			out[rel] = "F " + info.Mode().Perm().String() + " " + hex.EncodeToString(sum[:8])
		}
		return nil
	})
	return out
}

func diffTrees(a, c map[string]string) []string {
	var d []string
	for k, v := range a {
		if c[k] != v {
			d = append(d, fmt.Sprintf("%s: %q -> %q", k, v, c[k]))
		}
	}
	for k, v := range c {
		if _, ok := a[k]; !ok {
			d = append(d, fmt.Sprintf("%s: new %q", k, v))
		}
	}
	sort.Strings(d)
	return d
}

// temps lists leftovers of an installer run in the directories it writes: temp files of its renames and
// downloads (dot names, except an upload waiting for its run) and the transaction file.
func (b *box) temps() []string {
	var out []string
	for _, d := range []string{".claude-remote/crd", ".claude-remote/crd/bin", ".config/systemd/user",
		".config/systemd/user/default.target.wants"} {
		ents, _ := os.ReadDir(filepath.Join(b.home, d))
		for _, e := range ents {
			n := e.Name()
			if (strings.HasPrefix(n, ".") && !strings.HasPrefix(n, ".upload-")) || strings.HasPrefix(n, "install.txn") {
				out = append(out, d+"/"+n)
			}
		}
	}
	sort.Strings(out)
	return out
}

func (b *box) writeFile(rel, content string, mode fs.FileMode) {
	b.t.Helper()
	p := filepath.Join(b.home, rel)
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		b.t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(content), mode); err != nil {
		b.t.Fatal(err)
	}
}

func (b *box) readFile(rel string) string {
	data, err := os.ReadFile(filepath.Join(b.home, rel))
	if err != nil {
		return ""
	}
	return string(data)
}

// verbs are the systemctl verbs the installer may use (docs/crd.md "Installer"); the double records the rest as
// violations, this re-checks the recorded calls.
var verbs = map[string]bool{"show": true, "start": true, "stop": true, "restart": true, "reset-failed": true, "is-active": true}

func (b *box) checkCalls() {
	b.t.Helper()
	for _, c := range b.calls() {
		f := strings.Fields(c)
		if len(f) < 2 || f[0] != "--user" || !verbs[f[1]] {
			b.t.Errorf("systemctl call not allowed: %q", c)
		}
	}
}

func must(t testing.TB, cond bool, format string, args ...any) {
	t.Helper()
	if !cond {
		t.Fatalf(format, args...)
	}
}

func readLines(p string) []string {
	f, err := os.Open(p)
	if err != nil {
		return nil
	}
	defer f.Close()
	var out []string
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		out = append(out, sc.Text())
	}
	return out
}
