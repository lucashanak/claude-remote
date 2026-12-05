package daemon

// The contract B1b's two daemon-side parts build on (dodatek 1 A3): the login shell and the cgroup of a crd
// generation (paths.go), a SUB refused without ending the connection (stream.go, server.go) and the one opener that
// never follows a final link and, in test mode, never leaves the root (beneath.go).

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// withPasswd points passwdFile at a file with the given lines for one test.
func withPasswd(t *testing.T, r *testenv.Root, lines ...string) {
	t.Helper()
	f := filepath.Join(r.Dir, "passwd")
	if err := os.WriteFile(f, []byte(strings.Join(lines, "\n")+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	old := passwdFile
	passwdFile = f
	t.Cleanup(func() { passwdFile = old })
}

// fakeShell is an executable regular file under the root (never run).
func fakeShell(t *testing.T, r *testenv.Root, name string, mode os.FileMode) string {
	t.Helper()
	p := filepath.Join(r.Dir, name)
	if err := os.WriteFile(p, []byte("#!/bin/false\n"), mode); err != nil {
		t.Fatal(err)
	}
	return p
}

// A3: the login shell is field 7 of this uid's passwd line, never the home (field 6) and never another uid's.
func TestLoginShellIsField7(t *testing.T) {
	r := testenv.NewRoot(t)
	uid := strconv.Itoa(os.Getuid())
	other := fakeShell(t, r, "other-sh", 0o755)
	mine := fakeShell(t, r, "my-sh", 0o755)
	homeAsFile := fakeShell(t, r, "home-file", 0o755) // field 6 is an executable file too: only the field decides
	withPasswd(t, r, "root:x:0:0:root:/root:"+other, "x:x:"+uid+"9:1::"+r.Home+":"+other,
		"me:x:"+uid+":1:gecos:"+homeAsFile+":"+mine)
	sh, err := LoginShell()
	if err != nil || sh != mine {
		t.Fatalf("LoginShell = %q, %v; want %q", sh, err, mine)
	}
	if h, err := passwdHome(); err != nil || h != homeAsFile {
		t.Fatalf("passwdHome = %q, %v (field 6)", h, err)
	}
}

// A3: fail-closed. Anything but a clean absolute path to an executable regular file is an error, never a default.
func TestLoginShellFailsClosed(t *testing.T) {
	r := testenv.NewRoot(t)
	uid := strconv.Itoa(os.Getuid())
	ok := fakeShell(t, r, "sh-ok", 0o755)
	noexec := fakeShell(t, r, "sh-noexec", 0o644)
	line := func(shell string) string { return "me:x:" + uid + ":1::" + r.Home + ":" + shell }
	wd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	relOK, err := filepath.Rel(wd, ok) // relative, clean, and it resolves from the cwd to an executable file
	if err != nil || filepath.IsAbs(relOK) {
		t.Fatal(relOK, err)
	}
	cases := map[string][]string{
		"no line of this uid": {"root:x:0:0:root:/root:" + ok},
		"six fields":          {"me:x:" + uid + ":1::" + r.Home},
		"empty shell":         {line("")},
		"relative":            {line("bash")},
		"relative, resolves":  {line(relOK)},
		"not clean":           {line(filepath.Dir(ok) + "/./" + filepath.Base(ok))},
		"missing":             {line(filepath.Join(r.Dir, "nope"))},
		"directory":           {line(r.Home)},
		"not executable":      {line(noexec)},
	}
	for name, lines := range cases {
		withPasswd(t, r, lines...)
		if sh, err := LoginShell(); err == nil {
			t.Errorf("%s: LoginShell = %q, want an error", name, sh)
		}
	}
	old := passwdFile
	passwdFile = filepath.Join(r.Dir, "no-passwd")
	defer func() { passwdFile = old }()
	if sh, err := LoginShell(); err == nil {
		t.Errorf("without passwd: %q", sh)
	}
}

// A3: the box's own passwd gives this uid a usable shell (the rpc starter has one to run).
func TestLoginShellOfThisUser(t *testing.T) {
	sh, err := LoginShell()
	if err != nil || !filepath.IsAbs(sh) {
		t.Fatalf("LoginShell = %q, %v", sh, err)
	}
}

// A3 (H-N2): a crd generation's cgroup is exactly claude-remote-crd(-<n>)?.service, below this uid's user manager.
func TestIsCrdCgroup(t *testing.T) {
	uid := strconv.Itoa(os.Getuid())
	mgr := "/user.slice/user-" + uid + ".slice/user@" + uid + ".service"
	for cg, want := range map[string]bool{
		mgr + "/app.slice/claude-remote-crd.service":                                             true,
		mgr + "/app.slice/claude-remote-crd-2.service":                                           true,
		mgr + "/app.slice/claude-remote-crd-17.service":                                          true,
		mgr + "/claude-remote-crd.service":                                                       true,
		mgr + "/app.slice/claude-remote-crdX.service":                                            false,
		mgr + "/app.slice/claude-remote-crd2.service":                                            false,
		mgr + "/app.slice/claude-remote-crd-.service":                                            false,
		mgr + "/app.slice/claude-remote-crd-2x.service":                                          false,
		mgr + "/app.slice/claude-remote-crd-x.service":                                           false,
		mgr + "/app.slice/claude-remote-crd.service/sub":                                         false,
		mgr + "/app.slice/claude-remote-crd.service.d":                                           false,
		mgr + "/app.slice/xclaude-remote-crd.service":                                            false,
		mgr + "/app.slice/claude-remote-restore.service":                                         false,
		mgr + "/app.slice/run-r1.scope":                                                          false,
		"/system.slice/claude-remote-crd.service":                                                false,
		"/user.slice/user-0.slice/user@0.service/app.slice/claude-remote-crd.service":            uid == "0",
		"/user.slice/user-" + uid + ".slice/user@" + uid + "9.service/claude-remote-crd.service": false,
		"/claude-remote-crd.service":                                                             false,
		"claude-remote-crd.service":                                                              false,
		"":                                                                                       false,
	} {
		if IsCrdCgroup(cg) != want {
			t.Errorf("IsCrdCgroup(%q) != %v", cg, want)
		}
	}
}

// A3: CgroupOf(0) is this process's cgroup, the same as CgroupOf(own pid); this test does not run in a crd unit.
func TestCgroupOfThisProcess(t *testing.T) {
	a, err := CgroupOf(0)
	b, err2 := CgroupOf(os.Getpid())
	if err != nil || err2 != nil || a != b || !strings.HasPrefix(a, "/") {
		t.Fatalf("CgroupOf(0) = %q %v, CgroupOf(pid) = %q %v", a, err, b, err2)
	}
	if IsCrdCgroup(a) {
		t.Fatalf("the test runs in a crd cgroup: %q", a)
	}
	if _, err := CgroupOf(1 << 30); err == nil {
		t.Fatal("cgroup of a pid that cannot exist")
	}
}

// A3: Children is the reap's record, in the state directory, under the test root in test mode.
func TestChildrenPath(t *testing.T) {
	r := testenv.NewRoot(t)
	p, err := ResolveServe(env(testEnv(r)))
	if err != nil {
		t.Fatal(err)
	}
	if p.Children != filepath.Join(p.State, "children") || !p.UnderRoot(p.Children) {
		t.Fatalf("Children %q (state %q)", p.Children, p.State)
	}
}

// --- OpenBeneath ---

func beneathPaths(t *testing.T) (Paths, *testenv.Root) {
	t.Helper()
	r := testenv.NewRoot(t)
	p, err := ResolveServe(env(testEnv(r)))
	if err != nil {
		t.Fatal(err)
	}
	return p, r
}

func isLoop(err error) bool { return errors.Is(err, syscall.ELOOP) }

// hasCloexec reads the descriptor's flags from /proc/self/fdinfo (O_CLOEXEC is 02000000 there).
func hasCloexec(t *testing.T, f *os.File) bool {
	t.Helper()
	b, err := os.ReadFile("/proc/self/fdinfo/" + strconv.Itoa(int(f.Fd())))
	if err != nil {
		t.Fatal(err)
	}
	for _, l := range strings.Split(string(b), "\n") {
		if v, ok := strings.CutPrefix(l, "flags:"); ok {
			fl, err := strconv.ParseInt(strings.TrimSpace(v), 8, 64)
			if err != nil {
				t.Fatal(err)
			}
			return fl&syscall.O_CLOEXEC != 0
		}
	}
	t.Fatalf("no flags in fdinfo %q", b)
	return false
}

// A3 (P3): a regular file below the root opens for reading and for creating; the descriptor is close-on-exec.
func TestOpenBeneathOpensBelowTheRoot(t *testing.T) {
	p, _ := beneathPaths(t)
	dir := filepath.Join(p.Home, "d")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "f"), []byte("hello"), 0o600); err != nil {
		t.Fatal(err)
	}
	f, err := OpenBeneath(p, filepath.Join(dir, "f"), os.O_RDONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	b := make([]byte, 5)
	if n, err := f.Read(b); err != nil || string(b[:n]) != "hello" {
		t.Fatalf("read %q %v", b[:n], err)
	}
	if !hasCloexec(t, f) {
		t.Error("test-mode descriptor without FD_CLOEXEC")
	}
	f.Close()
	g, err := OpenBeneath(p, filepath.Join(dir, "new"), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	g.Close()
	if st, err := os.Lstat(filepath.Join(dir, "new")); err != nil || !st.Mode().IsRegular() || st.Mode().Perm() != 0o600 {
		t.Fatalf("created %v %v", st, err)
	}
}

// A3 (P3): a final link is never followed, also when it points to a file inside the root (os.Root alone would follow
// it): reading, appending and creating through it all fail with ELOOP, and a dangling link's target is not created.
func TestOpenBeneathNeverFollowsAFinalLinkInsideTheRoot(t *testing.T) {
	p, _ := beneathPaths(t)
	target := filepath.Join(p.Home, "target")
	if err := os.WriteFile(target, []byte("secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(p.Home, "link")
	testenv.SafeSymlink(t, "target", link)
	for _, fl := range []int{os.O_RDONLY, os.O_WRONLY | os.O_APPEND, os.O_RDWR | os.O_CREATE} {
		if f, err := OpenBeneath(p, link, fl, 0o600); err == nil || !isLoop(err) {
			if f != nil {
				f.Close()
			}
			t.Errorf("flags %#x through a link to a file in the root: %v", fl, err)
		}
	}
	dangling := filepath.Join(p.Home, "dangling")
	testenv.SafeSymlink(t, "made", dangling)
	if f, err := OpenBeneath(p, dangling, os.O_WRONLY|os.O_CREATE, 0o600); err == nil {
		f.Close()
		t.Fatal("created through a dangling link")
	}
	if _, err := os.Lstat(filepath.Join(p.Home, "made")); !os.IsNotExist(err) {
		t.Fatalf("the dangling link's target exists: %v", err)
	}
}

// A3 (P3): a directory on the way that is a link inside the root is followed (as in production); one that leads out
// of the root (here into another test root) is refused and nothing is created there.
func TestOpenBeneathStaysInTheRoot(t *testing.T) {
	p, _ := beneathPaths(t)
	in := filepath.Join(p.Home, "in")
	if err := os.Mkdir(in, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(in, "f"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	testenv.SafeSymlink(t, "in", filepath.Join(p.Home, "alias"))
	f, err := OpenBeneath(p, filepath.Join(p.Home, "alias", "f"), os.O_RDONLY, 0)
	if err != nil {
		t.Fatalf("a directory link inside the root: %v", err)
	}
	f.Close()

	other := testenv.NewRoot(t) // a directory outside p.Root (still inside the package root)
	testenv.SafeSymlink(t, other.Dir, filepath.Join(p.Home, "out"))
	if err := os.WriteFile(filepath.Join(other.Dir, "f"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if f, err := OpenBeneath(p, filepath.Join(p.Home, "out", "f"), os.O_RDONLY, 0); err == nil {
		f.Close()
		t.Fatal("read through a directory link out of the root")
	}
	if f, err := OpenBeneath(p, filepath.Join(p.Home, "out", "created"), os.O_WRONLY|os.O_CREATE, 0o600); err == nil {
		f.Close()
		t.Fatal("created through a directory link out of the root")
	}
	if _, err := os.Lstat(filepath.Join(other.Dir, "created")); !os.IsNotExist(err) {
		t.Fatalf("a file was created outside the root: %v", err)
	}
	for _, x := range []string{filepath.Join(p.Home, "..", "..", filepath.Base(other.Dir), "f"), "relative/f", p.Root,
		filepath.Join(other.Dir, "f"), "/etc/hostname"} {
		f, err := OpenBeneath(p, x, os.O_RDONLY, 0)
		if err == nil {
			f.Close()
		}
		if !errors.Is(err, ErrOutsideRoot) {
			t.Errorf("%s: %v, want ErrOutsideRoot", x, err)
		}
	}
}

// A3: opening a FIFO never blocks (O_NONBLOCK), in either mode.
func TestOpenBeneathNeverBlocksOnAFifo(t *testing.T) {
	p, _ := beneathPaths(t)
	fifo := filepath.Join(p.Home, "fifo")
	if err := syscall.Mkfifo(fifo, 0o600); err != nil {
		t.Fatal(err)
	}
	for _, q := range []Paths{p, {}} {
		done := make(chan error, 1)
		go func() {
			f, err := OpenBeneath(q, fifo, os.O_RDONLY, 0)
			if err == nil {
				f.Close()
			}
			done <- err
		}()
		select {
		case err := <-done:
			if err != nil {
				t.Fatalf("test=%v: %v", q.Test, err)
			}
		case <-time.After(3 * time.Second):
			t.Fatalf("test=%v: the open of a FIFO blocked", q.Test)
		}
	}
}

// A3: in production the path is opened as it is, never through a final link, close-on-exec.
func TestOpenBeneathInProduction(t *testing.T) {
	r := testenv.NewRoot(t)
	var p Paths // production: no root
	file := filepath.Join(r.Dir, "f")
	if err := os.WriteFile(file, []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	f, err := OpenBeneath(p, file, os.O_RDONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	if !hasCloexec(t, f) {
		t.Error("production descriptor without FD_CLOEXEC")
	}
	f.Close()
	link := filepath.Join(r.Dir, "l")
	testenv.SafeSymlink(t, "f", link)
	if f, err := OpenBeneath(p, link, os.O_RDONLY, 0); err == nil || !isLoop(err) {
		if f != nil {
			f.Close()
		}
		t.Fatalf("production followed a final link: %v", err)
	}
}

// --- SubRefused ---

// refuseStream is an ev provider whose Sub refuses while refuse is set (with the given Extra) and accepts otherwise.
type refuseStream struct {
	panicStream
	refuse atomic.Bool
	extra  crp.Obj
	subs   atomic.Int32
}

func (s *refuseStream) Sub(Conn, crp.Obj) (string, error) {
	s.subs.Add(1)
	if s.refuse.Load() {
		return "", &SubRefused{Code: crp.EBusy, Msg: "watch limit", Extra: s.extra}
	}
	return "", nil
}

func writeFrame(t *testing.T, c net.Conn, f crp.Frame) {
	t.Helper()
	b, err := crp.Encode(f)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := c.Write(b); err != nil {
		t.Fatal(err)
	}
}

// pingAlive proves the connection still serves: PING{t} is answered by PONG{t}.
func pingAlive(t *testing.T, c net.Conn, rd *crp.Reader, tv int64) {
	t.Helper()
	writeFrame(t, c, crp.NewFrame(crp.PING, crp.Obj{"t": tv}, nil))
	f, err := rd.Next()
	if err != nil || f.Type != crp.PONG || f.Header["t"] != tv {
		t.Fatalf("after the refusal: %s %v %v, want PONG t=%d", f.Type.Name(), f.Header, err, tv)
	}
}

// A3: a SUB its stream refuses is answered ERR{code, re:"SUB", st, msg, …Extra}; Extra never replaces code, re or st;
// the connection lives on (PING still answered), the stream is not subscribed, and a later SUB is served.
func TestSubRefusedAnswersErrAndKeepsTheConnection(t *testing.T) {
	st := &refuseStream{extra: crp.Obj{"wid": "w1", "code": "E_FORGED", "re": "PING", "st": "sess"}}
	st.refuse.Store(true)
	s := testServer(t, st)
	srv, cl := socketPair(t)
	done := make(chan struct{})
	go func() { s.handle(srv); close(done) }()
	clientHello(t, cl)
	rd := crp.NewReader(cl, crp.S2C)
	if w, err := rd.Next(); err != nil || w.Type != crp.WELCOME {
		t.Fatalf("first frame %s %v", w.Type.Name(), err)
	}
	writeFrame(t, cl, crp.NewFrame(crp.SUB, crp.Obj{"st": "ev"}, nil))
	f, err := rd.Next()
	if err != nil || f.Type != crp.ERR {
		t.Fatalf("answer to the refused SUB: %s %v %v", f.Type.Name(), f.Header, err)
	}
	want := map[string]any{"code": crp.EBusy, "re": "SUB", "st": "ev", "wid": "w1", "msg": "watch limit"}
	if len(f.Header) != len(want) {
		t.Errorf("ERR header %v, want %v", f.Header, want)
	}
	for k, v := range want {
		if f.Header[k] != v {
			t.Errorf("ERR.%s = %v, want %v (header %v)", k, f.Header[k], v, f.Header)
		}
	}
	pingAlive(t, cl, rd, 7)
	c := onlyConn(t, s)
	if _, ok := c.subs.Load("ev"); ok {
		t.Error("a refused SUB is recorded as a subscription")
	}
	st.refuse.Store(false)
	writeFrame(t, cl, crp.NewFrame(crp.SUB, crp.Obj{"st": "ev"}, nil))
	pingAlive(t, cl, rd, 8) // nothing queued before the PONG: an accepted SUB has no ERR
	if _, ok := c.subs.Load("ev"); !ok || st.subs.Load() != 2 {
		t.Errorf("the accepted SUB: subscribed=%v, Sub calls %d", ok, st.subs.Load())
	}
	cl.Close()
	<-done
}

// A3: a HELLO.resume entry its stream refuses: WELCOME first (spec §3.2), the stream not in WELCOME.resumed, then
// the ERR, and the connection lives on.
func TestResumeRefusalComesAfterWelcome(t *testing.T) {
	st := &refuseStream{}
	st.refuse.Store(true)
	s := testServer(t, st)
	srv, cl := socketPair(t)
	done := make(chan struct{})
	go func() { s.handle(srv); close(done) }()
	h := crp.Obj{"proto": []any{int64(1)}, "dev": "d", "link": "5b1e2f0c9a7d3e41", "att": int64(1), "ie": "0000000000000000",
		"app": "t", "feats": []any{"ev"}, "maxFrame": int64(crp.MinMaxFrame),
		"resume": map[string]any{"ev": map[string]any{"ep": "e", "seq": int64(1)}}}
	b, err := crp.Encode(crp.NewFrame(crp.HELLO, h, nil))
	if err != nil {
		t.Fatal(err)
	}
	pre := "crd-shim 1 {\"uid\":" + strconv.Itoa(os.Getuid()) + ",\"env\":{}}\n"
	if _, err := cl.Write(append(append([]byte(pre), crp.Magic...), b...)); err != nil {
		t.Fatal(err)
	}
	_ = cl.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := crp.SkipJunk(cl); err != nil {
		t.Fatal(err)
	}
	rd := crp.NewReader(cl, crp.S2C)
	w, err := rd.Next()
	if err != nil || w.Type != crp.WELCOME {
		t.Fatalf("first frame %s %v %v, want WELCOME", w.Type.Name(), w.Header, err)
	}
	if res, ok := crp.Sub(w.Header, "resumed"); ok && res["ev"] != nil {
		t.Errorf("WELCOME.resumed names the refused stream: %v", res)
	}
	f, err := rd.Next()
	if err != nil || f.Type != crp.ERR || f.Header["re"] != "SUB" || f.Header["st"] != "ev" || f.Header["code"] != crp.EBusy {
		t.Fatalf("second frame %s %v %v, want ERR re=SUB st=ev", f.Type.Name(), f.Header, err)
	}
	pingAlive(t, cl, rd, 9)
	if _, ok := onlyConn(t, s).subs.Load("ev"); ok {
		t.Error("the refused resume is recorded as a subscription")
	}
	cl.Close()
	<-done
}

// A3: a provider error that is not a SubRefused is still a protocol violation (BYE E_PROTO), wrapped or not; a
// wrapped SubRefused is a refusal.
func TestOnlySubRefusedKeepsTheConnection(t *testing.T) {
	if _, ok := any(&SubRefused{}).(error); !ok {
		t.Fatal("SubRefused is not an error")
	}
	var sr *SubRefused
	if !errors.As(errors.Join(errors.New("ctx"), &SubRefused{Code: crp.EOutput}), &sr) || sr.Code != crp.EOutput {
		t.Fatal("a wrapped SubRefused is not found")
	}
	s := testServer(t, resumeFailStream{})
	srv, cl := socketPair(t)
	done := make(chan struct{})
	go func() { s.handle(srv); close(done) }()
	clientHello(t, cl)
	rd := crp.NewReader(cl, crp.S2C)
	if w, err := rd.Next(); err != nil || w.Type != crp.WELCOME {
		t.Fatalf("first frame %s %v", w.Type.Name(), err)
	}
	writeFrame(t, cl, crp.NewFrame(crp.SUB, crp.Obj{"st": "ev"}, nil))
	for {
		f, err := rd.Next()
		if err != nil {
			t.Fatalf("no BYE before the end: %v", err)
		}
		if f.Type == crp.BYE {
			if f.Header["code"] != crp.EProto {
				t.Fatalf("BYE %v", f.Header)
			}
			break
		}
	}
	<-done
}

func onlyConn(t *testing.T, s *Server) *conn {
	t.Helper()
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.conns) != 1 {
		t.Fatalf("%d connections", len(s.conns))
	}
	for _, c := range s.conns {
		return c
	}
	return nil
}
