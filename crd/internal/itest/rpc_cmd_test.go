package itest

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math/rand"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/client"
	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/rpc"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The small commands over `rpc exec` (feature rpc.cmd, batch B7) against a real daemon on a private root. The tests know
// the wire (vectors 65-69) and the texts the app sends (rpc.Templates, the builders of vector 65), not the handler.

// Until the daemon offers rpc.cmd every test here fails with this line and no other.
const noRPCCmd = "no provider of rpc.cmd: WELCOME does not offer it"

func cmdHello(dev string, att int64) crp.Obj {
	return client.Hello(dev, link1, att, []string{"ev", "sess", "tx", "gzip", "in.once", "term.pty", "rpc.exec", crp.FeatRpcCmd}, nil)
}

// cmdConn is a connection that has several RPCs on their way at once.
type cmdConn struct {
	*tconn
	id   int64
	out  map[int64][]byte
	done map[int64]crp.Obj
}

func dialCmd(t *testing.T, r *testenv.Root, dev string) *cmdConn {
	t.Helper()
	return dialCmdEnv(t, r, dev, 1)
}

// dialCmdEnv connects with env ("K=v") laid over the environment the shim forwards: the commands of the connection run in it.
func dialCmdEnv(t *testing.T, r *testenv.Root, dev string, att int64, env ...string) *cmdConn {
	t.Helper()
	nc, err := net.DialTimeout("unix", r.Sock(), 2*time.Second)
	must(t, err)
	t.Cleanup(func() { nc.Close() })
	_ = nc.SetDeadline(time.Now().Add(5 * time.Second))
	_, err = nc.Write(client.Prelude(append(os.Environ(), env...)))
	must(t, err)
	c, err := client.Handshake(nc, cmdHello(dev, att))
	must(t, err)
	if !slices.Contains(featsOf(c.First), crp.FeatRpcCmd) {
		t.Fatal(noRPCCmd)
	}
	return wrapCmd(&tconn{t: t, nc: nc, c: c})
}

func wrapCmd(c *tconn) *cmdConn {
	_ = c.nc.SetDeadline(time.Time{}) // dial's 5 s are for the handshake
	return &cmdConn{tconn: c, out: map[int64][]byte{}, done: map[int64]crp.Obj{}}
}

// cmdReq is one RPC; exp 0 = the header has none.
type cmdReq struct {
	tag, cmd string
	stdin    []byte
	ms, exp  int64
}

func (c *cmdConn) start(q cmdReq) int64 {
	c.t.Helper()
	c.id++
	if q.ms == 0 {
		q.ms = 15_000
	}
	h := crp.Obj{"id": c.id, "m": "exec", "tag": q.tag, "cmd": q.cmd, "ms": q.ms, "kind": "short"}
	if q.exp != 0 {
		h["exp"] = q.exp
	}
	c.send(crp.RPC, h, q.stdin)
	return c.id
}

// await returns the RPCRES of id and the whole stdout.
func (c *cmdConn) await(id int64, d time.Duration) (crp.Obj, []byte) {
	c.t.Helper()
	for end := time.Now().Add(d); c.done[id] == nil; {
		f, err := c.next(time.Until(end))
		if err != nil {
			c.t.Fatalf("waiting for the answer of rpc %d: %v", id, err)
		}
		got, _ := crp.Int(f.Header, "id")
		switch f.Type {
		case crp.RPCPART:
			c.out[got] = append(c.out[got], f.Blob...)
		case crp.RPCRES:
			c.out[got], c.done[got] = append(c.out[got], f.Blob...), f.Header
		case crp.BYE:
			c.t.Fatalf("BYE %v", f.Header)
		}
	}
	return c.done[id], c.out[id]
}

func (c *cmdConn) call(q cmdReq) (crp.Obj, []byte) {
	c.t.Helper()
	return c.await(c.start(q), 30*time.Second)
}

// want fails unless the answer is `ok` with rc, or ok:false with the code (and the rule behind a space).
func (c *cmdConn) want(what string, res crp.Obj, want string) {
	c.t.Helper()
	got := fmt.Sprintf("rc=%v", res["rc"])
	if res["ok"] != true {
		got = fmt.Sprint(res["code"])
		if res["rule"] != nil {
			got += fmt.Sprintf(" %v", res["rule"])
		}
	}
	if got != want {
		c.t.Fatalf("%s: %s, want %s (%v)", what, got, want, res)
	}
}

func inMs(ms int64) int64 { return time.Now().UnixMilli() + ms }

// cmdText is template n of tag with its holes filled (name, text, name, text ...).
func cmdText(t *testing.T, tag string, n int, holes ...string) string {
	t.Helper()
	s := rpc.Templates(tag)[n]
	for i := 0; i < len(holes); i += 2 {
		s = strings.ReplaceAll(s, "{{"+holes[i]+"}}", holes[i+1])
	}
	if strings.Contains(s, "{{") {
		t.Fatalf("a hole of %s is not filled", tag)
	}
	return s
}

func shq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

func favAdd(t *testing.T, name string) string { return cmdText(t, "fav.write", 0, "Q1", shq(name)) }
func favDel(t *testing.T, name string) string { return cmdText(t, "fav.write", 1, "Q1", shq(name)) }

func shaHex(b []byte) string { s := sha256.Sum256(b); return hex.EncodeToString(s[:]) }

// saveCmd saves text over old (nil = there was no file); path is the template's hole P.
func saveCmd(t *testing.T, path string, old, text []byte) string {
	h := "-"
	if old != nil {
		h = shaHex(old)
	}
	return cmdText(t, "claudemd.save", 0, "P", path, "H1", shaHex(text), "H0", h)
}

// readBuilder is the command the app sends for a read (vector 65), by the site that builds it.
func readBuilder(t *testing.T, site string) (tag, cmd string) {
	t.Helper()
	var v struct {
		Expect struct {
			Builders []struct{ Site, Tag, Cmd string }
		}
	}
	goldenFile(t, "65-rpc-cmd-read.json", &v)
	for _, b := range v.Expect.Builders {
		if b.Site == site {
			return b.Tag, b.Cmd
		}
	}
	t.Fatalf("no builder %s in vector 65", site)
	return "", ""
}

func goldenFile(t *testing.T, name string, v any) {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(testenv.RepoRoot(), "protocol", "crp", "golden", name))
	must(t, err)
	must(t, json.Unmarshal(b, v))
}

// startVia is startDaemon behind the command line `via`, which must exec the daemon in its own place (the same pid).
func startVia(t *testing.T, r *testenv.Root, via ...string) *daemonProc {
	t.Helper()
	d := &daemonProc{t: t, root: r, stderr: &safeBuf{}, exited: make(chan struct{})}
	d.cmd = testenv.Command(t, append(r.Env(), "CRD_TEST_EXEC=1"), via[0], append(slices.Clone(via[1:]), self(t), "serve")...)
	d.cmd.Stderr = d.stderr
	must(t, d.cmd.Start())
	go func() {
		_ = d.cmd.Wait()
		d.code = d.cmd.ProcessState.ExitCode()
		close(d.exited)
	}()
	t.Cleanup(d.stop)
	waitFor(t, 10*time.Second, "the socket of crd", func() bool {
		nc, err := client.DialSocket(r.Sock())
		if err == nil {
			nc.Close()
		}
		return err == nil
	})
	return d
}

// stalls puts wrappers of programs in front of PATH: a wrapper runs the snippet <prog>.before before the real program and
// <prog>.after behind it; `stall` in a snippet stops there until release.
type stalls struct {
	t   *testing.T
	dir string
}

func newStalls(t *testing.T, r *testenv.Root, progs ...string) *stalls {
	t.Helper()
	s := &stalls{t, filepath.Join(r.Dir, "stall")}
	must(t, os.Mkdir(s.dir, 0o700))
	for _, p := range progs {
		must(t, os.WriteFile(filepath.Join(s.dir, p), []byte("#!/bin/bash\nD='"+s.dir+"'\nPATH=${PATH#\"$D:\"}\n"+
			"stall() { echo $$ >> \"$D/at\"; while [ ! -e \"$D/go\" ]; do sleep 0.02; done; }\n"+
			"a=; [ -f \"$D/"+p+".after\" ] && a=$(cat \"$D/"+p+".after\")\n"+
			"[ -f \"$D/"+p+".before\" ] && . \"$D/"+p+".before\"\n"+
			"[ -n \"$a\" ] || exec "+p+" \"$@\"\n"+p+" \"$@\"; rc=$?; eval \"$a\"; exit $rc\n"), 0o700))
	}
	return s
}

func (s *stalls) env() string { return "PATH=" + s.dir + ":" + os.Getenv("PATH") }
func (s *stalls) arm(hook, snippet string) {
	must(s.t, os.WriteFile(filepath.Join(s.dir, hook), []byte(snippet+"\n"), 0o600))
}
func (s *stalls) disarm(hook string) { must(s.t, testenv.SafeRemoveAll(filepath.Join(s.dir, hook))) }
func (s *stalls) release()           { must(s.t, os.WriteFile(filepath.Join(s.dir, "go"), nil, 0o600)) }

// reached waits until a wrapper stalls and returns its pid.
func (s *stalls) reached() (pid int) {
	s.t.Helper()
	waitFor(s.t, 10*time.Second, "the stall", func() bool {
		pid, _ = strconv.Atoi(strings.TrimSpace(fileText(s.dir, "at")))
		return pid > 1
	})
	return pid
}

func ended(pid int) bool {
	b, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	return err != nil || strings.Contains(string(b), ") Z ")
}

func favPath(r *testenv.Root) string { return filepath.Join(r.Home, ".claude-remote", "favorites") }

func favorites(r *testenv.Root) []string {
	b, _ := os.ReadFile(favPath(r))
	return strings.Fields(string(b))
}

// homeTree lists what a command could have left under HOME, crd's own directory left out.
func homeTree(r *testenv.Root) (out []string) {
	_ = filepath.WalkDir(r.Home, func(p string, e os.DirEntry, err error) error {
		if err == nil && e.IsDir() && p == filepath.Join(r.Home, ".claude-remote", "crd") {
			return filepath.SkipDir
		}
		out = append(out, p)
		return nil
	})
	return out
}

// C-10: rpc.cmd stands between rpc.exec and gzip, only beside rpc.exec, only for a client that asked for it. A client
// that did not ask (an app of before) gets the same answers as from an older daemon, and `logship` runs for nobody else.
func TestCmdNegotiation(t *testing.T) {
	r := testenv.NewRoot(t)
	startDaemon(t, r)
	c := dialCmd(t, r, "android-new")
	feats := featsOf(c.c.First)
	if i := slices.Index(feats, crp.FeatRpcCmd); i < 1 || feats[i-1] != "rpc.exec" || i+1 >= len(feats) || feats[i+1] != "gzip" {
		t.Fatalf("order of %v", feats)
	}
	old := wrapCmd(dial(t, r, client.Hello("android-old", link2, 1, []string{"ev", "sess", "tx", "gzip", "in.once", "term.pty", "rpc.exec"}, nil)))
	want := slices.DeleteFunc(slices.Clone(feats), func(f string) bool { return f == crp.FeatRpcCmd })
	if got := featsOf(old.c.First); !slices.Equal(got, want) {
		t.Fatalf("an old client gets %v, want %v", got, want)
	}
	var v struct {
		Expect struct {
			Rules          map[string]struct{ Feature bool }
			WithoutFeature map[string]*string
		}
	}
	goldenFile(t, "65-rpc-cmd-read.json", &v)
	if len(v.Expect.WithoutFeature) != len(v.Expect.Rules) || len(v.Expect.Rules) < 20 {
		t.Fatalf("vector 65: %d tags", len(v.Expect.Rules))
	}
	before := homeTree(r)
	for tag, rule := range v.Expect.WithoutFeature {
		q := cmdReq{tag: tag, cmd: `echo ran; echo x > "$HOME/ran"`, exp: inMs(5000)}
		if tag == "logship" { // the text and the header are right: only the feature is missing
			q.cmd, q.stdin = cmdText(t, tag, 0, "L", "old-client.log"), []byte("line\n")
		}
		if tag == "fav.write" {
			q.cmd = favAdd(t, "claude-server-old")
		}
		res, _ := old.call(q)
		if rule != nil {
			old.want(tag, res, crp.EDenied+" "+*rule)
			if now := homeTree(r); !slices.Equal(now, before) {
				t.Fatalf("%s ran without the feature: %v", tag, now)
			}
			continue
		}
		old.want(tag, res, "rc=0")
		must(t, testenv.SafeRemoveAll(filepath.Join(r.Home, "ran")))
	}

	r2 := testenv.NewRoot(t)
	startDaemon(t, r2, "ITEST_RPC_INIT_FAILS=1")
	if fs := featsOf(dial(t, r2, cmdHello("android-new", 1)).c.First); slices.Contains(fs, crp.FeatRpcCmd) || slices.Contains(fs, "rpc.exec") {
		t.Fatalf("without an rpc side: %v", fs)
	}
}

// C-2, C-3: every refused row of vectors 66 and 67 gets its rule from the running daemon and starts no process; the
// limits of stdin and stdout are the tag's, and the older tags keep theirs.
func TestCmdRefusedRunsNothing(t *testing.T) {
	r := testenv.NewRoot(t)
	d := startDaemon(t, r)
	c := dialCmd(t, r, "android-refuse")
	before, n := homeTree(r), 0
	for _, file := range []string{"66-rpc-cmd-template.json", "67-rpc-cmd-stdin.json"} {
		var v struct {
			Expect struct {
				Cases []struct {
					Tag, Cmd string
					Rule     *string
					Stdin    int
				}
			}
		}
		goldenFile(t, file, &v)
		for _, k := range v.Expect.Cases {
			if k.Rule == nil {
				continue
			}
			n++
			want := *k.Rule
			if k.Stdin > 256<<10 {
				want = "size" // asked before the rules of a tag (vector 67)
			}
			res, _ := c.call(cmdReq{tag: k.Tag, cmd: k.Cmd, stdin: make([]byte, k.Stdin), exp: inMs(10_000)})
			c.want(fmt.Sprintf("%s %.80q stdin=%d", k.Tag, k.Cmd, k.Stdin), res, crp.EDenied+" "+want)
		}
	}
	if n < 100 {
		t.Fatalf("only %d refused rows", n)
	}
	if now := homeTree(r); !slices.Equal(now, before) {
		t.Fatalf("refused commands left %v", now)
	}
	if own := testenv.Orphans(d.pid()); len(own) != 0 {
		t.Fatalf("processes %v", own)
	}
	for _, k := range []struct {
		tag       string
		in, bytes int
		want      string
	}{
		{"closed.list", 0, 128 << 10, "rc=0"}, {"closed.list", 0, 128<<10 + 1, crp.EOutput}, {"closed.list", 1, 1, crp.EDenied + " stdin"},
		{"flags", 256 << 10, 1 << 20, "rc=0"}, {"reconcile", 256 << 10, 8 << 20, "rc=0"}, {"reconcile", 0, 8<<20 + 1, crp.EOutput},
	} {
		res, out := c.call(cmdReq{tag: k.tag, cmd: "head -c " + strconv.Itoa(k.bytes) + " /dev/zero", stdin: make([]byte, k.in)})
		c.want(fmt.Sprintf("%+v", k), res, k.want)
		if k.want == "rc=0" && len(out) != k.bytes {
			t.Fatalf("%+v: %d bytes", k, len(out))
		}
	}
}

// C-5: a write needs `exp`, at most 20 s ahead; behind it nothing starts, and that is E_EXPIRED, not a refusal. The
// template comes first. A read does not look at `exp`.
func TestCmdExp(t *testing.T) {
	r := testenv.NewRoot(t)
	startDaemon(t, r)
	c := dialCmd(t, r, "android-exp")
	add := favAdd(t, "claude-server-late")
	for _, k := range []struct {
		what string
		q    cmdReq
		want string
	}{
		{"no exp", cmdReq{tag: "fav.write", cmd: add}, crp.EDenied + " exp"},
		{"21 s ahead", cmdReq{tag: "fav.write", cmd: add, exp: inMs(21_000)}, crp.EDenied + " exp"},
		{"held on its way behind exp", cmdReq{tag: "fav.write", cmd: add, exp: inMs(-1)}, crp.EExpired},
		{"another text, late", cmdReq{tag: "fav.write", cmd: add + "; true", exp: inMs(-1)}, crp.EDenied + " template"},
		{"a late save", cmdReq{tag: "claudemd.save", cmd: saveCmd(t, `~/'CLAUDE.md'`, nil, []byte("x")), stdin: []byte("x"), exp: inMs(-1)}, crp.EExpired},
		{"a late log", cmdReq{tag: "logship", cmd: cmdText(t, "logship", 0, "L", "a.log"), stdin: []byte("x\n"), exp: inMs(-1)}, crp.EExpired},
	} {
		res, _ := c.call(k.q)
		c.want(k.what, res, k.want)
	}
	if _, err := os.Stat(filepath.Join(r.Home, "CLAUDE.md")); err == nil || len(favorites(r)) != 0 {
		t.Fatal("a refused or late write ran")
	}
	if _, err := os.Stat(filepath.Join(r.Home, ".claude-remote", "logs")); err == nil {
		t.Fatal("a late log ran")
	}
	res, out := c.call(cmdReq{tag: "sess.list", cmd: "echo read", exp: inMs(-60_000)})
	c.want("a read with an old exp", res, "rc=0")
	if string(out) != "read\n" {
		t.Fatalf("%q", out)
	}
	res, _ = c.call(cmdReq{tag: "fav.write", cmd: add, exp: inMs(19_000)})
	c.want("in time", res, "rc=0")
	if got := favorites(r); !slices.Equal(got, []string{"claude-server-late"}) {
		t.Fatalf("favorites %v", got)
	}
}

// C-5: an "add" admitted in time waits for favorites.lock behind its `exp`. It is over by exp + 1 s, whatever its `ms`
// said, so the "remove" the user made next is the last word: the client sends it 2 s behind `exp`.
func TestCmdAWaitingFavoriteEndsWithItsExp(t *testing.T) {
	r := testenv.NewRoot(t)
	startDaemon(t, r)
	c := dialCmd(t, r, "android-lock")
	must(t, os.MkdirAll(filepath.Dir(favPath(r)), 0o700))
	must(t, os.WriteFile(favPath(r), []byte("claude-server-kept\n"), 0o600))
	lock, err := os.OpenFile(favPath(r)+".lock", os.O_CREATE|os.O_RDWR, 0o600)
	must(t, err)
	defer lock.Close()
	must(t, syscall.Flock(int(lock.Fd()), syscall.LOCK_EX))
	exp := inMs(900)
	res, _ := c.call(cmdReq{tag: "fav.write", cmd: favAdd(t, "claude-server-star"), ms: 1900, exp: exp})
	c.want("the add", res, crp.ETimeout)
	if late := time.Now().UnixMilli() - exp; late < 0 || late > 1500 {
		t.Fatalf("the add ended %d ms behind its exp", late)
	}
	res, _ = c.call(cmdReq{tag: "fav.write", cmd: favAdd(t, "claude-server-star"), ms: 15_000, exp: inMs(900)})
	c.want("the add with a long ms", res, crp.ETimeout)
	exp = inMs(0)
	// under the 3 s the command itself waits for the lock: a survivor would write now
	must(t, syscall.Flock(int(lock.Fd()), syscall.LOCK_UN))
	time.Sleep(time.Until(time.UnixMilli(exp + 2000)))
	if got := favorites(r); !slices.Equal(got, []string{"claude-server-kept"}) {
		t.Fatalf("written behind exp: %v", got)
	}
	res, _ = c.call(cmdReq{tag: "fav.write", cmd: favDel(t, "claude-server-star"), exp: inMs(5000)})
	c.want("the remove", res, "rc=0")
	time.Sleep(1500 * time.Millisecond)
	if got := favorites(r); !slices.Equal(got, []string{"claude-server-kept"}) {
		t.Fatalf("the removed star is back: %v", got)
	}
}

// C-5: two devices at once, 500 writes (add, remove, move) on names of their own: every answer is a success and the file
// ends with exactly what each device wanted.
func TestCmdTwoDevicesLoseNoFavorite(t *testing.T) {
	r := testenv.NewRoot(t)
	startDaemon(t, r)
	must(t, os.MkdirAll(filepath.Dir(favPath(r)), 0o700))
	must(t, os.WriteFile(favPath(r), []byte("claude-server-kept\n"), 0o600))
	want := map[string]bool{"claude-server-kept": true}
	var mu sync.Mutex
	var wg sync.WaitGroup
	errs := make(chan string, 2)
	device := func(c *cmdConn, dev string, seed int64) string {
		rnd, mine := rand.New(rand.NewSource(seed)), map[string]bool{}
		for i := range scaled(250, 500) {
			a, b := fmt.Sprintf("%s-ž'%d", dev, rnd.Intn(12)), fmt.Sprintf("%s-ž'%d", dev, rnd.Intn(12))
			tag, cmd := "fav.write", favAdd(t, a)
			switch k := rnd.Intn(4); {
			case k == 0:
				cmd = favDel(t, a)
				delete(mine, a)
			case k == 1 && a != b:
				tag, cmd = "fav.move", cmdText(t, "fav.move", 0, "Q1", shq(a), "Q2", shq(b))
				if mine[a] {
					delete(mine, a)
					mine[b] = true
				}
			default:
				mine[a] = true
			}
			h := crp.Obj{"id": int64(i + 1), "m": "exec", "tag": tag, "cmd": cmd, "ms": int64(15_000), "kind": "short", "exp": inMs(15_000)}
			if err := c.c.Send(crp.NewFrame(crp.RPC, h, nil)); err != nil {
				return err.Error()
			}
			for {
				f, err := c.next(30 * time.Second)
				if err != nil {
					return err.Error()
				}
				if f.Type != crp.RPCRES {
					continue
				}
				if rc, _ := crp.Int(f.Header, "rc"); f.Header["ok"] != true || rc != 0 {
					return fmt.Sprintf("%s write %d: %v", dev, i, f.Header)
				}
				break
			}
		}
		mu.Lock()
		defer mu.Unlock()
		for n := range mine {
			want[n] = true
		}
		return ""
	}
	for i, dev := range []string{"android-a", "desktop-b"} {
		c := dialCmd(t, r, dev)
		wg.Add(1)
		go func() {
			defer wg.Done()
			if e := device(c, dev, int64(i+1)); e != "" {
				errs <- e
			}
		}()
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		t.Error(e)
	}
	got := favorites(r)
	if len(got) != len(want) {
		t.Fatalf("%d favorites, want %d: %v", len(got), len(want), got)
	}
	for _, n := range got {
		if !want[n] {
			t.Fatalf("%q nobody wanted", n)
		}
	}
	if tmp, _ := filepath.Glob(favPath(r) + ".tmp.*"); len(tmp) != 0 {
		t.Fatalf("left behind: %v", tmp)
	}
}

// C-4: a save of CLAUDE.md cut anywhere leaves the whole old or the whole new file, and what the user saves next stays:
// A -> B with an unknown end, then back to A, is A. Cut by a lost connection, by `exp` (also when the command does not
// listen to TERM) and by a SIGKILL of the daemon, in the middle of the write, before the rename and before the answer.
func TestCmdACutSaveKeepsAWholeFile(t *testing.T) {
	a, b := []byte(strings.Repeat("stará řádka\n", 2000)), []byte(strings.Repeat("nová řádka!\n", 2100))
	for _, at := range []struct{ name, hook, snippet string }{
		{"writing", "cat.before", "head -c 1000; stall"},
		{"renaming", "mv.before", "stall"},
		{"answering", "mv.after", "stall"},
	} {
		for _, end := range []string{"lost", "exp", "deaf", "kill"} {
			t.Run(at.name+"/"+end, func(t *testing.T) {
				t.Parallel()
				r := testenv.NewRoot(t)
				s := newStalls(t, r, "cat", "mv")
				d := startDaemon(t, r)
				p := filepath.Join(r.Home, "it's ž", "CLAUDE.md")
				must(t, os.Mkdir(filepath.Dir(p), 0o700))
				must(t, os.WriteFile(p, a, 0o640))
				whole := func(when string) {
					t.Helper()
					got, _ := os.ReadFile(p)
					want := a
					if at.name == "answering" {
						want = b
					}
					if !bytes.Equal(got, want) {
						t.Fatalf("%s: %d bytes, not the whole file", when, len(got))
					}
				}
				snippet := at.snippet
				if end == "deaf" {
					snippet = "trap '' TERM\n" + snippet
				}
				s.arm(at.hook, snippet)
				c := dialCmdEnv(t, r, "android-save", 1, s.env())
				exp := inMs(3000)
				if end == "lost" {
					exp = inMs(9000) // the loss itself must end it, long before
				}
				id := c.start(cmdReq{tag: "claudemd.save", cmd: saveCmd(t, `~/'it'\''s ž/CLAUDE.md'`, a, b), stdin: b, exp: exp})
				child := s.reached()
				whole("stalled")
				switch end {
				case "lost":
					c.nc.Close()
				case "kill":
					d.signal(syscall.SIGKILL)
					d.wait(5 * time.Second)
					startDaemon(t, r) // its start reaps what the killed one left
				default:
					res, _ := c.await(id, 10*time.Second)
					c.want("the stalled save", res, crp.ETimeout)
				}
				limit := time.Until(time.UnixMilli(exp + 1900))
				if end == "lost" {
					limit = min(limit, 5*time.Second)
				}
				waitFor(t, limit, "the end of the stalled command", func() bool { return ended(child) })
				whole("cut")
				if tmp, _ := filepath.Glob(filepath.Join(filepath.Dir(p), "CLAUDE.md.*")); len(tmp) > 1 {
					t.Fatalf("left behind: %v", tmp)
				}
				time.Sleep(time.Until(time.UnixMilli(exp + 2000)))
				s.disarm(at.hook)
				c = dialCmdEnv(t, r, "android-save", 2, s.env())
				res, _ := c.call(cmdReq{tag: "claudemd.save", cmd: saveCmd(t, `~/'it'\''s ž/CLAUDE.md'`, b, a), stdin: a, exp: inMs(8000)})
				c.want("back to A", res, "rc=0")
				s.release()
				time.Sleep(300 * time.Millisecond)
				if got, _ := os.ReadFile(p); !bytes.Equal(got, a) {
					t.Fatalf("the cut save came through behind the next one: %d bytes", len(got))
				}
				if st, _ := os.Stat(p); st.Mode().Perm() != 0o640 {
					t.Fatalf("mode %v", st.Mode())
				}
			})
		}
	}
}

// C-4: what Claude wrote meanwhile is never overwritten, a link stays a link, a repeated save is a success, a write that
// runs out of room fails and leaves the old file and nothing else, and the limit of 32 KiB holds on the byte.
func TestCmdSaveEndsWholeOrNotAtAll(t *testing.T) {
	r := testenv.NewRoot(t)
	s := newStalls(t, r, "cat")
	startDaemon(t, r)
	var c *cmdConn
	var dir, real, link string
	project := func(r *testenv.Root) {
		dir = filepath.Join(r.Home, "p")
		real, link = filepath.Join(dir, "real.md"), filepath.Join(dir, "CLAUDE.md")
		must(t, os.Mkdir(dir, 0o700))
		must(t, os.WriteFile(real, []byte("A"), 0o604))
		must(t, os.Chmod(real, 0o604))
		testenv.SafeSymlink(t, "real.md", link)
	}
	save := func(old, text []byte) crp.Obj {
		res, _ := c.call(cmdReq{tag: "claudemd.save", cmd: saveCmd(t, `~/'p/CLAUDE.md'`, old, text), stdin: text, exp: inMs(10_000)})
		return res
	}
	holds := func(want string) {
		t.Helper()
		got, _ := os.ReadFile(real)
		st, _ := os.Stat(real)
		tgt, _ := os.Readlink(link)
		ents, _ := os.ReadDir(dir)
		if string(got) != want || st.Mode().Perm() != 0o604 || tgt != "real.md" || len(ents) != 2 {
			t.Fatalf("%d bytes, mode %v, link to %q, %d entries", len(got), st.Mode(), tgt, len(ents))
		}
	}
	project(r)
	c = dialCmdEnv(t, r, "android-md", 1, s.env())
	c.want("A -> B", save([]byte("A"), []byte("B")), "rc=0")
	c.want("the same again", save([]byte("A"), []byte("B")), "rc=0")
	holds("B")
	s.arm("cat.before", "stall")
	id := c.start(cmdReq{tag: "claudemd.save", cmd: saveCmd(t, `~/'p/CLAUDE.md'`, []byte("B"), []byte("C")), stdin: []byte("C"), exp: inMs(10_000)})
	s.reached()
	must(t, os.WriteFile(real, []byte("claude's"), 0o604))
	s.release()
	res, _ := c.await(id, 10*time.Second)
	c.want("changed meanwhile", res, "rc=9")
	holds("claude's")
	s.disarm("cat.before")
	big := bytes.Repeat([]byte("ž"), 16<<10)
	c.want("32 KiB", save([]byte("claude's"), big), "rc=0")
	c.want("32 KiB and one", save(big, append(slices.Clone(big), 'x')), crp.EDenied+" stdin")
	holds(string(big))
	c.want("an empty file", save(big, []byte{}), "rc=0")
	holds("")

	// no room: the daemon and its children may write 16 KiB to a file
	r = testenv.NewRoot(t)
	project(r)
	startVia(t, r, "bash", "-c", `ulimit -f 16; exec "$0" "$@"`)
	c = dialCmd(t, r, "android-full")
	c.want("no room", save([]byte("A"), big), "rc=1")
	holds("A")
}

// C-8: a flush that cuts a log over 40 MB stalls before its rename until its `exp`. The flushes the client sends 2 s
// behind it stay in the log, whole and once: the old command never puts its shorter copy over them.
func TestCmdALateCutNeverDropsNewLogLines(t *testing.T) {
	r := testenv.NewRoot(t)
	s := newStalls(t, r, "mv")
	startDaemon(t, r)
	c := dialCmdEnv(t, r, "android-log", 1, s.env())
	logs := filepath.Join(r.Home, ".claude-remote", "logs")
	must(t, os.MkdirAll(logs, 0o700))
	p := filepath.Join(logs, "android-1.log")
	line := strings.Repeat("o", 99) + "\n"
	must(t, os.WriteFile(p, []byte(strings.Repeat(line, 41_943_040/100+1000)), 0o600))
	ship := func(text string, exp int64) cmdReq {
		return cmdReq{tag: "logship", cmd: cmdText(t, "logship", 0, "L", "android-1.log"), stdin: []byte(text), exp: exp}
	}
	exp := inMs(4000)
	s.arm("mv.before", "stall")
	id := c.start(ship("first\n", exp))
	s.reached()
	res, _ := c.await(id, 10*time.Second)
	c.want("the stalled flush", res, crp.ETimeout)
	time.Sleep(time.Until(time.UnixMilli(exp + 2000)))
	s.disarm("mv.before")
	for i := range 3 {
		res, _ := c.call(ship(fmt.Sprintf("--- flush %d ---\nnew %d\n", i, i), inMs(10_000)))
		c.want("a flush", res, "rc=0")
	}
	s.release()
	time.Sleep(500 * time.Millisecond)
	got, err := os.ReadFile(p)
	must(t, err)
	if !bytes.HasSuffix(got, []byte(line+"--- flush 0 ---\nnew 0\n--- flush 1 ---\nnew 1\n--- flush 2 ---\nnew 2\n")) {
		t.Fatalf("the log ends with %q", got[max(0, len(got)-200):])
	}
	if len(got) > 41_943_040 || len(got) < 37_748_736-200 {
		t.Fatalf("%d bytes left", len(got))
	}
	res, _ = c.call(ship(strings.Repeat("x", 16<<10+1), inMs(5000)))
	c.want("over 16 KiB", res, crp.EDenied+" stdin")
}

// C-11: no name, path, text, command or output of the app reaches crd's own files, whatever became of the command. The
// answers themselves carry them (the control).
func TestCmdLogsNoContent(t *testing.T) {
	r := testenv.NewRoot(t)
	d := startDaemon(t, r, "CRD_TEST_STATS_MS=200")
	c := dialCmd(t, r, "android-priv")
	secret := func(k string) string { return fmt.Sprintf("%s%08x", k, rand.Uint32()) }
	name, folder, text, line, mail := secret("jmeno"), secret("slozka"), secret("text"), secret("radek"), secret("posta")+"@example.org"
	must(t, os.Mkdir(filepath.Join(r.Home, folder), 0o700))
	acc := filepath.Join(r.Home, ".claude-remote", "accounts", mail)
	must(t, os.MkdirAll(acc, 0o700))
	must(t, os.WriteFile(filepath.Join(acc, ".claude.json"), []byte(`{"oauthAccount":{"emailAddress":"`+mail+`"}}`), 0o600))
	path := `~/'` + folder + `/CLAUDE.md'`
	listTag, list := readBuilder(t, "AccountService.LIST_ACCOUNTS_QUICK_CMD")
	readTag, read := readBuilder(t, "RemoteOpsService.readClaudeMdCmd")
	read = strings.Replace(read, "claude-remote/CLAUDE.md", folder+"/CLAUDE.md", 1)
	saveNew := saveCmd(t, path, nil, []byte(text))
	steps := []struct {
		q    cmdReq
		want string
	}{
		{cmdReq{tag: "fav.write", cmd: favAdd(t, "claude-server-"+name), exp: inMs(15_000)}, "rc=0"},
		{cmdReq{tag: "fav.write", cmd: favAdd(t, name), exp: inMs(-5)}, crp.EExpired},
		{cmdReq{tag: "fav.write", cmd: favAdd(t, name)}, crp.EDenied + " exp"},
		{cmdReq{tag: "fav.write", cmd: "echo " + name, exp: inMs(15_000)}, crp.EDenied + " template"},
		{cmdReq{tag: "claudemd.save", cmd: saveNew, stdin: []byte(text), exp: inMs(15_000)}, "rc=0"},
		{cmdReq{tag: "claudemd.save", cmd: saveNew, stdin: []byte(text + "?"), exp: inMs(15_000)}, "rc=1"},
		{cmdReq{tag: "claudemd.save", cmd: saveCmd(t, path, nil, []byte(text+"2")), stdin: []byte(text + "2"), exp: inMs(15_000)}, "rc=9"},
		{cmdReq{tag: readTag, cmd: read}, "rc=0"},
		{cmdReq{tag: "logship", cmd: cmdText(t, "logship", 0, "L", "android-1.log"), stdin: []byte(line + "\n"), exp: inMs(15_000)}, "rc=0"},
		{cmdReq{tag: listTag, cmd: list}, "rc=0"},
		{cmdReq{tag: "sess.list", cmd: "echo " + name + "; tmux new -s " + name}, crp.EDenied + " tmux-verb:new"},
		{cmdReq{tag: "sess.list", cmd: "echo " + name + "; sleep 5", ms: 100}, crp.ETimeout},
		{cmdReq{tag: "sess.list", cmd: "yes " + name + " | head -c 200000"}, crp.EOutput},
	}
	var seen []byte
	for _, k := range steps {
		res, out := c.call(k.q)
		c.want(k.q.tag, res, k.want)
		h, _ := crp.Canon(res)
		if !strings.HasPrefix(k.want, "rc=") && bytes.Contains(h, []byte(name)) {
			t.Fatalf("an error carries the name: %s", h)
		}
		seen = append(seen, out...)
	}
	for _, s := range []string{"FAV claude-server-" + name, text, mail} {
		if !bytes.Contains(seen, []byte(s)) {
			t.Fatalf("control: %q in no answer", s)
		}
	}
	time.Sleep(500 * time.Millisecond) // a stats line behind the last command
	if n := strings.Count(d.log(), "ev=rpc "); n != len(steps) {
		t.Fatalf("%d rpc lines, want %d:\n%s", n, len(steps), d.log())
	}
	own := d.stderr.String()
	must(t, filepath.WalkDir(filepath.Join(r.Home, ".claude-remote", "crd"), func(p string, e os.DirEntry, err error) error {
		if err == nil && e.Type().IsRegular() {
			b, _ := os.ReadFile(p)
			own += p + "\n" + string(b)
		}
		return err
	}))
	for _, s := range []string{name, folder, text, line, mail, "favorites", "sha256sum"} {
		if strings.Contains(own, s) {
			t.Errorf("%q in crd's own files", s)
		}
	}
	if t.Failed() {
		t.Log(own)
	}
}

// C-12: 200 reads at once from five devices: never more than 6 run for one device and 16 on the host, what does not fit
// is refused before it starts, and afterwards every slot and all the memory is back.
func TestCmdTwoHundredReadsAtOnce(t *testing.T) {
	r := testenv.NewRoot(t)
	d := startDaemon(t, r)
	var cs []*cmdConn
	for i := range 5 {
		cs = append(cs, dialCmd(t, r, fmt.Sprintf("android-%d", i)))
		must(t, os.MkdirAll(filepath.Join(r.Home, "n", strconv.Itoa(i)), 0o700))
	}
	storm := func() (ran, busy int) {
		all := make([][]int64, len(cs))
		for i, c := range cs {
			for range 40 {
				// how many run beside this one, for this device and for all, then an answer of nearly the full size
				all[i] = append(all[i], c.start(cmdReq{tag: "dir.list", cmd: fmt.Sprintf(
					`echo x >> "$HOME/ran"; : > "$HOME/n/%[1]d/$$"; sleep 0.4; echo $(ls "$HOME/n/%[1]d" | wc -l) $(ls "$HOME"/n/* | grep -c '^[0-9]') end; rm "${HOME:?}/n/%[1]d/$$"; head -c 130000 /dev/zero`, i)}))
			}
		}
		for i, c := range cs {
			for _, id := range all[i] {
				res, out := c.await(id, 60*time.Second)
				if res["code"] == crp.EBusy {
					busy++
					continue
				}
				c.want("a read", res, "rc=0")
				ran++
				var own, host int
				if n, _ := fmt.Sscan(string(out[:min(len(out), 20)]), &own, &host); n != 2 || len(out) < 130_000 {
					t.Fatalf("%d bytes, %.20q", len(out), out)
				}
				if own > 6 || host > 16 {
					t.Fatalf("%d at once for one device, %d on the host", own, host)
				}
				delete(c.out, id)
			}
		}
		if started := strings.Count(fileText(r.Home, "ran"), "x"); started != ran {
			t.Fatalf("%d started, %d answered: a refused one ran", started, ran)
		}
		must(t, testenv.SafeRemoveAll(filepath.Join(r.Home, "ran")))
		return ran, busy
	}
	ran, busy := storm()
	if ran < 16 || busy == 0 {
		t.Fatalf("ran %d, refused %d: no load", ran, busy)
	}
	// the heap swings by a few MB between two collections: the most of three storms against the least of the next three
	most, least := int64(0), int64(1<<30)
	for i := range 6 {
		storm()
		if i < 3 {
			most = max(most, rssKBOf(d.pid()))
		} else {
			least = min(least, rssKBOf(d.pid()))
		}
	}
	if least > most*11/10 {
		t.Fatalf("at least %d KiB after storms 5 to 7, at most %d after 2 to 4", least, most)
	}
	var ids []int64
	for range 6 { // all six slots of a device are free again
		ids = append(ids, cs[0].start(cmdReq{tag: "sess.list", cmd: "sleep 0.3; echo ok"}))
	}
	for _, id := range ids {
		res, _ := cs[0].await(id, 10*time.Second)
		cs[0].want("behind the storm", res, "rc=0")
	}
}

// C-12: the 32 MiB of output of all RPCs are taken when a write answers. It ran, so its answer is E_OUTPUT, never
// E_BUSY ("nothing started", which the client would repeat); an older tag keeps its E_BUSY. Then the room is back.
func TestCmdAFullBufferIsNeverBusy(t *testing.T) {
	r := testenv.NewRoot(t)
	startDaemon(t, r)
	hog, c := dialCmd(t, r, "desktop-hog"), dialCmd(t, r, "android-fav")
	for round := range 2 {
		var ids []int64
		for i := range 4 {
			ids = append(ids, hog.start(cmdReq{tag: "reconcile", ms: 60_000, cmd: fmt.Sprintf(
				`head -c 8388608 /dev/zero; : > "$HOME/full%[1]d"; while [ ! -e "$HOME/go" ]; do sleep 0.05; done; rm "${HOME:?}/full%[1]d"`, i)}))
		}
		waitFor(t, 20*time.Second, "32 MiB on their way", func() bool {
			full, _ := filepath.Glob(filepath.Join(r.Home, "full*"))
			return len(full) == 4
		})
		time.Sleep(300 * time.Millisecond) // the last pieces out of the pipes
		star := fmt.Sprintf("claude-server-%d", round)
		res, _ := c.call(cmdReq{tag: "fav.write", cmd: favAdd(t, star), exp: inMs(10_000)})
		c.want("a write without room for its answer", res, crp.EOutput)
		if got := favorites(r); len(got) != round+1 || got[round] != star {
			t.Fatalf("favorites %v", got)
		}
		res, _ = c.call(cmdReq{tag: "sess.list", cmd: "echo x"})
		c.want("a read without room", res, crp.EOutput)
		res, _ = c.call(cmdReq{tag: "health", cmd: "echo x"})
		c.want("an older tag without room", res, crp.EBusy)
		must(t, os.WriteFile(filepath.Join(r.Home, "go"), nil, 0o600))
		for _, id := range ids {
			res, out := hog.await(id, 30*time.Second)
			hog.want("a hog", res, "rc=0")
			if len(out) != 8<<20 {
				t.Fatalf("%d bytes", len(out))
			}
			delete(hog.out, id)
		}
		must(t, testenv.SafeRemoveAll(filepath.Join(r.Home, "go")))
	}
	res, _ := c.call(cmdReq{tag: "sess.list", cmd: "echo x"})
	c.want("with room again", res, "rc=0")
}

// C-12: 16 history lists over transcripts with lines of megabytes, the daemon and its children in a scope of 256 MiB. The
// kernel ends children (they carry oom_score_adj 1000), never the daemon, and an answer with its end line is the whole one: the client
// takes any other for a cut one (Stage A, then "incomplete").
func TestCmdHistoryListsUnderMemoryPressure(t *testing.T) {
	scope := []string{"env", fmt.Sprintf("XDG_RUNTIME_DIR=/run/user/%d", os.Getuid()), "systemd-run", "--user", "--scope", "--quiet", "--collect",
		"-p", "MemoryMax=256M", "-p", "MemorySwapMax=0", "-p", "OOMPolicy=continue", "env", "XDG_RUNTIME_DIR=" + os.Getenv("XDG_RUNTIME_DIR")}
	if out, err := testenv.Command(t, nil, scope[0], append(slices.Clone(scope[1:]), "true")...).CombinedOutput(); err != nil {
		t.Skipf("no transient user scope here (on the box this test is mandatory): %v %s", err, out)
	}
	if testenv.Command(t, nil, "sh", "-c", "command -v jq").Run() != nil {
		t.Skip("no jq")
	}
	r := testenv.NewRoot(t)
	dir := filepath.Join(r.Home, ".claude", "projects", "-x")
	must(t, os.MkdirAll(dir, 0o700))
	for i := range 3 {
		var b bytes.Buffer
		for range 20 {
			fmt.Fprintf(&b, `{"cwd":"/x","message":{"content":[{"type":"text","text":"konec %d %s"}]}}`+"\n", i, strings.Repeat("slovo ", 300_000))
		}
		must(t, os.WriteFile(filepath.Join(dir, fmt.Sprintf("00000000-0000-4000-8000-%012d.jsonl", i)), b.Bytes(), 0o600))
	}
	d := startVia(t, r, scope...)
	cg, _ := os.ReadFile(fmt.Sprintf("/proc/%d/cgroup", d.pid()))
	events := filepath.Join("/sys/fs/cgroup", strings.TrimPrefix(strings.TrimSpace(string(cg)), "0::"), "memory.events")
	kills := func() (n int) {
		b, err := os.ReadFile(events)
		must(t, err)
		for _, l := range strings.Split(string(b), "\n") {
			if f := strings.Fields(l); len(f) == 2 && f[0] == "oom_kill" {
				n, _ = strconv.Atoi(f[1])
			}
		}
		return n
	}
	cs := []*cmdConn{dialCmd(t, r, "android-0"), dialCmd(t, r, "android-1"), dialCmd(t, r, "android-2")}
	tag, cmd := readBuilder(t, "ClaudeHistoryScanner.buildCommand")
	res, adj := cs[0].call(cmdReq{tag: tag, cmd: "cat /proc/self/oom_score_adj"})
	cs[0].want("the score of a child", res, "rc=0")
	if string(adj) != "1000\n" {
		t.Fatalf("oom_score_adj of a child %q", adj)
	}
	stop, peak := make(chan struct{}), make(chan int, 1)
	go func() { // the largest jq of one list
		for most := 0; ; {
			select {
			case <-stop:
				peak <- most
				return
			case <-time.After(20 * time.Millisecond):
			}
			for _, pid := range testenv.Orphans(d.pid()) {
				if comm, _ := os.ReadFile(fmt.Sprintf("/proc/%d/comm", pid)); string(comm) == "jq\n" {
					most = max(most, statusKB(pid, "VmHWM"))
				}
			}
		}
	}()
	res, whole := cs[0].call(cmdReq{tag: tag, cmd: cmd, ms: 60_000})
	close(stop)
	jq := <-peak
	cs[0].want("one alone", res, "rc=0")
	const end = "\n__CR_HISTORY_END__\n"
	if kills() != 0 || strings.Count(string(whole), "\tkonec ") != 3 || !strings.HasSuffix(string(whole), end) {
		t.Fatalf("one alone: %d kills, %.600q", kills(), whole)
	}
	ids := make([]int64, 16)
	for i := range ids {
		ids[i] = cs[i%3].start(cmdReq{tag: tag, cmd: cmd, ms: 60_000})
	}
	same, cut, lied := 0, 0, 0
	for i, id := range ids {
		res, out := cs[i%3].await(id, 90*time.Second)
		if rc, _ := crp.Int(res, "rc"); res["ok"] != true || rc < 0 {
			continue // no result: the client asks Stage A
		}
		if bytes.Equal(out, whole) {
			same++
		} else if cut++; strings.Contains("\n"+string(out), end) {
			lied++
		}
	}
	t.Logf("%d kills by the kernel, %d whole answers, %d cut (%d with an end line); peak of the daemon %d KiB, of one jq over a 36 MB tail %d KiB",
		kills(), same, cut, lied, statusKB(d.pid(), "VmHWM"), jq)
	if kills() == 0 {
		t.Fatal("no memory pressure: the test says nothing")
	}
	if exitedWithin(d, 100*time.Millisecond) {
		t.Fatalf("the daemon ended: %s", d.stderr.String())
	}
	if lied != 0 {
		t.Errorf("%d answers with an end line are not the whole list", lied)
	}
	res, out := cs[0].call(cmdReq{tag: tag, cmd: cmd, ms: 60_000})
	cs[0].want("behind the pressure", res, "rc=0")
	if !bytes.Equal(out, whole) {
		t.Fatal("another list behind the pressure")
	}
}
