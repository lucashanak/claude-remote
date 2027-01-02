package rpc

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// Feature rpc.cmd in the handler: the order of the checks, that a refusal starts nothing, `exp`, the limits per tag
// (batch B7-3; the verdicts themselves are in template_test.go and in goldentest).

func newCmdConn(id string) *fconn {
	c := newConn(id)
	c.cmd = true
	return c
}

// expFrame is an RPC with `exp` in `in` from now.
func expFrame(id int64, tag, cmd string, ms int64, in time.Duration, blob []byte) crp.Frame {
	f := rpcFrame(id, tag, cmd, ms, blob)
	f.Header["exp"] = time.Now().Add(in).UnixMilli()
	return f
}

func (g *rig) send(t *testing.T, c *fconn, f crp.Frame) result {
	t.Helper()
	if err := g.h.Exec(c, f); err != nil {
		t.Fatal(err)
	}
	id, _ := crp.Int(f.Header, "id")
	return await(t, c, id, 20*time.Second)
}

// countStarts makes every child leave a byte in a file; the returned function reads how many have started.
func (g *rig) countStarts(t *testing.T) func() int {
	t.Helper()
	log, sh := filepath.Join(g.r.Dir, "starts"), filepath.Join(g.r.Dir, "sh")
	if err := os.WriteFile(sh, []byte("#!/bin/sh\nprintf x >> '"+log+"'\nexec '"+g.h.shell+"' \"$@\"\n"), 0o700); err != nil {
		t.Fatal(err)
	}
	g.h.shell = sh
	return func() int {
		b, _ := os.ReadFile(log)
		return len(b)
	}
}

func sum(b []byte) string {
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

func favAdd(name string) string {
	return fillHoles(templates["fav.write"][0], map[string]string{"{{Q1}}": "'" + name + "'"})
}
func favDel(name string) string {
	return fillHoles(templates["fav.write"][1], map[string]string{"{{Q1}}": "'" + name + "'"})
}
func mdSave(path string, text []byte, old string) string {
	return fillHoles(templates["claudemd.save"][0], map[string]string{"{{P}}": path, "{{H1}}": sum(text), "{{H0}}": old})
}

func (g *rig) home(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(g.p.Home, name))
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	return string(b)
}

const favorites = ".claude-remote/favorites"

// The four writes run and do what their builders say; the reads need no exp.
func TestCmdWritesRun(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	if err := os.Mkdir(filepath.Join(g.p.Home, "it's"), 0o755); err != nil {
		t.Fatal(err)
	}
	full := []byte(strings.Repeat("ř", 16<<10)) // 32 KiB, the largest stdin of the tag
	line := []byte("--- flush ---\n" + strings.Repeat("x", 16<<10-15) + "\n")
	mv := fillHoles(templates["fav.move"][0], map[string]string{"{{Q1}}": "'a b'", "{{Q2}}": "'c'"})
	for i, x := range []struct {
		tag, cmd  string
		blob      []byte
		rc        int64
		file, has string
	}{
		{"fav.write", favAdd("a b"), nil, 0, favorites, "a b\n"},
		{"fav.write", favAdd("x"), nil, 0, favorites, "a b\nx\n"},
		{"fav.write", favDel("x"), nil, 0, favorites, "a b\n"},
		{"fav.move", mv, nil, 0, favorites, "c\n"},
		{"claudemd.save", mdSave(`~/'it'\''s/CLAUDE.md'`, full, "-"), full, 0, "it's/CLAUDE.md", string(full)},
		{"claudemd.save", mdSave(`~/'it'\''s/CLAUDE.md'`, nil, "-"), nil, 9, "it's/CLAUDE.md", string(full)},
		{"claudemd.save", mdSave(`~/'it'\''s/CLAUDE.md'`, nil, sum(full)), nil, 0, "it's/CLAUDE.md", ""},
		{"logship", fillHoles(templates["logship"][0], nil), line, 0, ".claude-remote/logs/android-706cbd7b.log", string(line)},
	} {
		if r := g.send(t, c, expFrame(int64(i+1), x.tag, x.cmd, 10000, 15*time.Second, x.blob)); okRC(t, r) != x.rc {
			t.Fatalf("%d %s: %v %q", i, x.tag, r.res, r.out)
		}
		if got := g.home(t, x.file); got != x.has {
			t.Fatalf("%d %s: %s has %d bytes %.60q", i, x.tag, x.file, len(got), got)
		}
	}
	// exp of a tag without it is not read
	if r := g.send(t, c, expFrame(100, "sess.list", "echo ok", 5000, -time.Hour, nil)); okRC(t, r) != 0 || string(r.out) != "ok\n" {
		t.Fatalf("%v %q", r.res, r.out)
	}
}

// Every recorded refusal of vectors 66 and 67, and the ones that need a clock or a connection, through the handler:
// E_DENIED with its rule, no process. Where a command breaks two checks the earlier one answers.
func TestCmdRefusalStartsNothing(t *testing.T) {
	g := newRig(t)
	starts := g.countStarts(t)
	c, old := newCmdConn("c1"), newConn("c2")
	id := int64(0)
	refused := func(c *fconn, f crp.Frame, rule string) {
		t.Helper()
		id++
		f.Header["id"] = id
		if r := g.send(t, c, f); r.res["code"] != crp.EDenied || r.res["rule"] != rule {
			t.Errorf("%v stdin %d: %v, want rule %s", f.Header, len(f.Blob), r.res, rule)
		}
	}
	for _, name := range []string{"66-rpc-cmd-template", "67-rpc-cmd-stdin"} {
		b, err := os.ReadFile(filepath.Join(filepath.Dir(genPy(t)), name+".json"))
		if err != nil {
			t.Fatal(err)
		}
		var v struct {
			Expect struct {
				Cases []struct {
					Tag, Cmd string
					Stdin    int
					Rule     *string
				}
			}
		}
		if err := json.Unmarshal(b, &v); err != nil {
			t.Fatal(err)
		}
		n := 0
		for _, x := range v.Expect.Cases {
			if x.Rule != nil {
				rule := *x.Rule
				if x.Stdin > maxStdin { // the size check of the handler comes first
					rule = "size"
				}
				refused(c, expFrame(0, x.Tag, x.Cmd, 1000, 10*time.Second, make([]byte, x.Stdin)), rule)
				n++
			}
		}
		if n < 5 {
			t.Fatalf("%s: %d refusals", name, n)
		}
	}
	add, ok, far := favAdd("a"), 10*time.Second, 25*time.Second
	noExp := func(tag, cmd string, blob []byte) crp.Frame { return rpcFrame(0, tag, cmd, 1000, blob) }
	text := noExp("fav.write", add, nil)
	text.Header["exp"] = fmt.Sprint(time.Now().Add(ok).UnixMilli())
	spawn := noExp("fav.write", strings.Repeat("\x00", 33<<10), nil)
	spawn.Header["m"] = "spawn"
	one := []byte("x")
	for _, x := range []struct {
		f    crp.Frame
		rule string
	}{
		{spawn, "m:spawn"},
		{noExp("fav.write", strings.Repeat("\x00", 33<<10), nil), "size"},
		{noExp("fav.write", "kill-server\x00", one), "nul"},
		{noExp("fav.write", add+"; eval true", one), "cmd:eval"},
		{noExp("fav.write", add+"; true", one), "stdin"},
		{noExp("fav.write", add+"; true", nil), "template"},
		{noExp("fav.write", add, nil), "exp"},
		{text, "exp"},
		{expFrame(0, "fav.write", add, 1000, far, nil), "exp"},
		{expFrame(0, "logship", "cat", 1000, ok, one), "template"},
	} {
		refused(c, x.f, x.rule)
	}
	// without the feature: no tag of rpc.cmd runs, logship neither
	for tag, r := range tagRules {
		if r.Feature {
			cmd := "true"
			if r.Template {
				cmd = fillHoles(templates[tag][0], nil)
			}
			refused(old, expFrame(0, tag, cmd, 1000, ok, nil), "tag:"+tag)
		}
	}
	time.Sleep(300 * time.Millisecond)
	if n := starts(); n != 0 {
		t.Fatalf("%d processes started by refused commands", n)
	}
	if ls, _ := filepath.Glob(filepath.Join(g.p.Home, ".claude-remote*")); len(ls) != 0 {
		t.Fatalf("files of refused commands: %v", ls)
	}
	// the counter counts, and a connection of today keeps its tags
	if g.exec(t, old, 9001, "health", "true", 5000); starts() != 1 {
		t.Fatalf("%d starts after one command", starts())
	}
}

// bare is an RPCConn that cannot tell its features.
type bare struct{ c *fconn }

func (b bare) ID() string                    { return b.c.ID() }
func (b bare) Send(f crp.Frame)              { b.c.Send(f) }
func (b bare) Dev() string                   { return b.c.Dev() }
func (b bare) Done() <-chan struct{}         { return b.c.Done() }
func (b bare) PreludeEnv() map[string]string { return b.c.env }

func TestCmdNeedsAConnectionThatTells(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	if err := g.h.Exec(bare{c}, rpcFrame(1, "sess.list", "true", 1000, nil)); err != nil {
		t.Fatal(err)
	}
	if r := await(t, c, 1, 5*time.Second); r.res["rule"] != "tag:sess.list" {
		t.Fatalf("%v", r.res)
	}
}

// The limits are the tag's own: 128 KiB of stdout for rpc.cmd, 256 KiB of stdin and 8 MiB of stdout for flags and
// the seven tags of before.
func TestCmdLimitsPerTag(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	id := int64(0)
	for tag, r := range tagRules {
		if r.Template {
			continue
		}
		want := 8 << 20
		if r.Feature {
			want = 128 << 10
		}
		id += 2
		if a := g.exec(t, c, id, tag, fmt.Sprintf("head -c %d /dev/zero", want), 20000); okRC(t, a) != 0 || len(a.out) != want {
			t.Errorf("%s: %v, %d bytes of %d", tag, a.res, len(a.out), want)
		}
		a := g.exec(t, c, id+1, tag, fmt.Sprintf("head -c %d /dev/zero; exit 4", want+1), 20000)
		if rc, _ := crp.Int(a.res, "rc"); a.res["code"] != crp.EOutput || rc != 4 || a.parts != 0 || len(a.out) != 0 {
			t.Errorf("%s: %v parts %d", tag, a.res, a.parts)
		}
	}
	for i, tag := range []string{"flags", "health", "git.status"} {
		if a := g.send(t, c, rpcFrame(int64(1000+i), tag, "wc -c", 5000, make([]byte, 256<<10))); strings.TrimSpace(string(a.out)) != "262144" {
			t.Errorf("%s: %v %q", tag, a.res, a.out)
		}
	}
}

func (g *rig) lockFavorites(t *testing.T) (unlock func()) {
	t.Helper()
	d := filepath.Join(g.p.Home, ".claude-remote")
	if err := os.MkdirAll(d, 0o755); err != nil {
		t.Fatal(err)
	}
	f, err := os.OpenFile(filepath.Join(d, "favorites.lock"), os.O_RDWR|os.O_CREATE, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX); err != nil {
		t.Fatal(err)
	}
	return func() { f.Close() }
}

// An "add" admitted just before its exp waits for favorites.lock: it ends at exp, not at its ms, and once the lock is
// free only the later "remove" and "add" count (C-5).
func TestCmdWriteEndsAtExp(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	unlock := g.lockFavorites(t)
	defer unlock()
	r := g.send(t, c, expFrame(1, "fav.write", favAdd("late"), 10000, 700*time.Millisecond, nil))
	if rc, _ := crp.Int(r.res, "rc"); r.res["code"] != crp.ETimeout || rc != -1 {
		t.Fatalf("%v", r.res)
	}
	if r.at < 500*time.Millisecond || r.at > 700*time.Millisecond+termGrace+killWait {
		t.Fatalf("ended after %v", r.at)
	}
	unlock()
	time.Sleep(300 * time.Millisecond)
	if s := g.home(t, favorites); s != "" {
		t.Fatalf("a write behind its exp: %q", s)
	}
	if r := g.send(t, c, expFrame(2, "fav.write", favAdd("b"), 10000, 5*time.Second, nil)); okRC(t, r) != 0 {
		t.Fatalf("%v", r.res)
	}
	if r := g.send(t, c, expFrame(3, "fav.write", favDel("late"), 10000, 5*time.Second, nil)); okRC(t, r) != 0 || g.home(t, favorites) != "b\n" {
		t.Fatalf("%v %q", r.res, g.home(t, favorites))
	}
	// the shorter of ms and exp counts
	unlock = g.lockFavorites(t)
	defer unlock()
	if r := g.send(t, c, expFrame(4, "fav.write", favAdd("ms"), 300, 15*time.Second, nil)); r.res["code"] != crp.ETimeout || r.at > 2*time.Second {
		t.Fatalf("%v after %v", r.res, r.at)
	}
}

// E_EXPIRED: exp passed at the start, during the checks and while the admission waited for its lock; it is answered
// before E_BUSY, a stopped handler answers nothing, and no process starts.
func TestCmdExpiredStartsNothing(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	t.Cleanup(func() { beforeAdmit = nil })
	starts := g.countStarts(t)
	expired := func(id int64, in time.Duration) {
		t.Helper()
		r := g.send(t, c, expFrame(id, "fav.write", favAdd("a"), 5000, in, nil))
		if _, rule := r.res["rule"]; r.res["code"] != crp.EExpired || rule {
			t.Fatalf("rpc %d: %v", id, r.res)
		}
	}
	expired(1, -time.Millisecond)
	expired(2, 0)
	beforeAdmit = func() { time.Sleep(300 * time.Millisecond) }
	expired(3, 200*time.Millisecond)
	beforeAdmit = func() {
		g.h.mu.Lock()
		time.AfterFunc(300*time.Millisecond, g.h.mu.Unlock)
	}
	expired(4, 200*time.Millisecond)
	beforeAdmit = func() { g.h.mu.Lock(); g.h.stopping = true; g.h.mu.Unlock() }
	if err := g.h.Exec(c, expFrame(5, "fav.write", favAdd("a"), 5000, -time.Second, nil)); err != nil {
		t.Fatal(err)
	}
	beforeAdmit = nil
	select {
	case f := <-c.ch:
		t.Fatalf("answer while stopped: %v", f.Header)
	case <-time.After(100 * time.Millisecond):
	}
	g.h.Resume()
	if starts() != 0 {
		t.Fatalf("%d starts", starts())
	}
	for i := int64(10); i < 10+maxPerConn; i++ {
		if err := g.h.Exec(c, rpcFrame(i, "health", "sleep 3", 9000, nil)); err != nil {
			t.Fatal(err)
		}
	}
	expired(20, -time.Second)
	for i, wait := range []func(){
		func() { time.Sleep(300 * time.Millisecond) },
		func() { g.h.mu.Lock(); time.AfterFunc(300*time.Millisecond, g.h.mu.Unlock) },
	} { // the clock of the admission is the one under its lock: a full connection does not hide the end of exp
		beforeAdmit = wait
		expired(int64(22+i), 200*time.Millisecond)
	}
	beforeAdmit = nil
	if r := g.send(t, c, expFrame(21, "fav.write", favAdd("a"), 5000, 5*time.Second, nil)); r.res["code"] != crp.EBusy {
		t.Fatalf("a full connection: %v", r.res)
	}
	for i := 0; i < maxPerConn; i++ {
		<-c.ch
	}
	if s := g.home(t, favorites); s != "" {
		t.Fatalf("favorites %q", s)
	}
	got := map[string]string{}
	g.h.Stats(func(k, v string) { got[k] = v })
	if got["denied"] != "0" || strings.Count(g.logText(t), "rule=expired") < 6 {
		t.Fatalf("stats %v\n%s", got, g.logText(t))
	}
}

// runLate hands run a job that was admitted before: until is what is left of it, ms is longer.
func (g *rig) runLate(t *testing.T, c *fconn, id int64, cmd string, left time.Duration) result {
	t.Helper()
	j := &job{c: c, id: id, tag: "fav.write", ms: 10000, kill: make(chan string), start: time.Now(),
		limits: tagRules["fav.write"], until: time.Now().Add(left)}
	g.h.mu.Lock()
	g.h.byConn[c] = map[int64]*job{id: j}
	g.h.jobs[j] = true
	g.h.wg.Add(1)
	g.h.mu.Unlock()
	go g.h.run(j, cmd, nil, g.h.childEnv(c, j.tag))
	return await(t, c, id, 15*time.Second)
}

// The end of a write counts from its admission: nothing left before the start = E_EXPIRED without a process, and the
// timer gets only the rest.
func TestCmdTimeCountsFromAdmission(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	starts := g.countStarts(t)
	if r := g.runLate(t, c, 1, "true", -time.Millisecond); r.res["code"] != crp.EExpired {
		t.Fatalf("%v", r.res)
	}
	time.Sleep(200 * time.Millisecond)
	if starts() != 0 || g.running() != 0 {
		t.Fatalf("%d starts, %d running", starts(), g.running())
	}
	if r := g.runLate(t, c, 2, "sleep 5", 400*time.Millisecond); r.res["code"] != crp.ETimeout || r.at > 2*time.Second {
		t.Fatalf("%v after %v", r.res, r.at)
	}
	if n := openPipes(t); n > 0 {
		for i := 0; i < 50; i++ {
			g.runLate(t, c, int64(10+i), "true", -time.Millisecond)
		}
		if m := openPipes(t); m > n+4 {
			t.Fatalf("%d pipes after 50 expired writes, %d before", m, n)
		}
	}
}

func openPipes(t *testing.T) (n int) {
	t.Helper()
	fds, _ := filepath.Glob("/proc/self/fd/*")
	for _, f := range fds {
		if l, _ := os.Readlink(f); strings.HasPrefix(l, "pipe:") {
			n++
		}
	}
	return n
}

// No room in the host's buffer once the command runs: E_OUTPUT for the tags of rpc.cmd (E_BUSY would say that nothing
// ran), E_BUSY as before for the older ones.
func TestCmdFullBufferIsEOutput(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	fill := func(n int64) {
		g.h.mu.Lock()
		g.h.hostBuf = n
		g.h.mu.Unlock()
	}
	fill(maxHostBuffer)
	w := g.send(t, c, expFrame(1, "fav.write", favAdd("a"), 5000, 5*time.Second, nil))
	if _, hasRC := crp.Int(w.res, "rc"); w.res["code"] != crp.EOutput || !hasRC || len(w.out) != 0 {
		t.Errorf("fav.write: %v %q", w.res, w.out)
	}
	if r := g.exec(t, c, 2, "sess.list", "echo x; sleep 5", 9000); r.res["code"] != crp.EOutput || r.at > 3*time.Second {
		t.Errorf("sess.list: %v after %v", r.res, r.at)
	}
	if r := g.exec(t, c, 3, "health", "echo x; sleep 5", 9000); r.res["code"] != crp.EBusy {
		t.Errorf("health: %v", r.res)
	}
	fill(0)
	if r := g.exec(t, c, 4, "sess.list", "echo x", 9000); okRC(t, r) != 0 || string(r.out) != "x\n" {
		t.Errorf("after: %v %q", r.res, r.out)
	}
}

// 200 reads at once from four connections: never more than 6 a connection and 16 on the host, the rest E_BUSY without
// a start, and every slot and byte comes back (C-12).
func TestCmd200ReadsAtOnce(t *testing.T) {
	g := newRig(t)
	starts := g.countStarts(t)
	var cs []*fconn
	for i := 0; i < 4; i++ {
		cs = append(cs, newCmdConn(fmt.Sprintf("c%d", i)))
	}
	for i := 0; i < 200; i++ {
		if err := g.h.Exec(cs[i%4], rpcFrame(int64(i), "history.list", "head -c 100000 /dev/zero; sleep 2", 9000, nil)); err != nil {
			t.Fatal(err)
		}
	}
	ran, busy := 0, 0
	for k, c := range cs {
		mine := 0
		for n := 0; n < 50; {
			f := <-c.ch
			if f.Type != crp.RPCRES {
				continue
			}
			n++
			if f.Header["code"] == crp.EBusy {
				busy++
			} else if ok, _ := crp.Bool(f.Header, "ok"); ok {
				mine++
			} else {
				t.Fatalf("%v", f.Header)
			}
		}
		if mine > maxPerConn {
			t.Errorf("connection %d ran %d", k, mine)
		}
		ran += mine
	}
	if ran != maxPerHost || busy != 200-maxPerHost || starts() != maxPerHost {
		t.Fatalf("ran %d busy %d starts %d", ran, busy, starts())
	}
	left := func() (jobs, conns int, buf int64) {
		g.h.mu.Lock()
		defer g.h.mu.Unlock()
		return len(g.h.jobs), len(g.h.byConn), g.h.hostBuf
	}
	jobs, conns, buf := left()
	// the slot is free before the answer is sent, its bytes only behind it: they are held until then
	for i := 0; i < 100 && (jobs != 0 || conns != 0 || buf != 0); i++ {
		time.Sleep(10 * time.Millisecond)
		jobs, conns, buf = left()
	}
	if jobs != 0 || conns != 0 || buf != 0 {
		t.Fatalf("left: %d jobs, %d connections, %d bytes", jobs, conns, buf)
	}
	if r := g.exec(t, cs[0], 999, "sess.list", "echo x", 5000); okRC(t, r) != 0 {
		t.Fatalf("%v", r.res)
	}
}

// Nothing of a command, its stdin, its output, a path or an account e-mail reaches the log or an error answer (C-11).
func TestCmdKeepsContentOutOfTheLog(t *testing.T) {
	g := newRig(t)
	c := newCmdConn("c1")
	const mark = "zq7secret"
	mail, text := mark+"@example.org", []byte(mark+" text\n")
	_ = os.Mkdir(filepath.Join(g.p.Home, mark), 0o755)
	path := "~/'" + mark + "/CLAUDE.md'"
	errAnswer := func(r result) {
		t.Helper()
		if ok, _ := r.res["ok"].(bool); ok || strings.Contains(fmt.Sprint(r.res), mark) || len(r.out) != 0 {
			t.Errorf("answer %v %q", r.res, r.out)
		}
	}
	okRC(t, g.send(t, c, expFrame(1, "claudemd.save", mdSave(path, text, "-"), 5000, 9*time.Second, text)))
	okRC(t, g.send(t, c, expFrame(2, "fav.write", favAdd(mark), 5000, 9*time.Second, nil)))
	okRC(t, g.send(t, c, expFrame(3, "logship", fillHoles(templates["logship"][0], nil), 5000, 9*time.Second, text)))
	if r := g.exec(t, c, 4, "accounts.list", "echo "+mail+"; echo "+mail+" >&2", 5000); okRC(t, r) != 0 || string(r.out) != mail+"\n" {
		t.Fatalf("%v %q", r.res, r.out)
	}
	errAnswer(g.send(t, c, expFrame(5, "claudemd.save", mdSave(path, text, "-")+"; true", 5000, 9*time.Second, text)))
	errAnswer(g.send(t, c, expFrame(6, "claudemd.save", mdSave(path, text, "-"), 5000, -time.Second, text)))
	errAnswer(g.send(t, c, expFrame(7, "fav.write", favAdd(mark), 5000, time.Hour, nil)))
	errAnswer(g.send(t, c, expFrame(8, "fav.write", favAdd(mark), 5000, 9*time.Second, text)))
	errAnswer(g.exec(t, c, 9, "accounts.list", "yes "+mail+" | head -c 200000", 5000))
	errAnswer(g.exec(t, c, 10, "accounts.list", "echo "+mail+"; sleep 5", 300))
	for i := 0; i < 500 && (g.running() > 0 || g.held() != 0); i++ { // a job gives its bytes back behind its answer
		time.Sleep(10 * time.Millisecond)
	}
	g.h.mu.Lock()
	g.h.hostBuf = maxHostBuffer
	g.h.mu.Unlock()
	errAnswer(g.exec(t, c, 11, "accounts.list", "echo "+mail, 5000))
	g.h.shell, g.h.choom = "/nonexistent/sh", false
	errAnswer(g.send(t, c, expFrame(12, "fav.write", favAdd(mark), 5000, 9*time.Second, nil)))
	lg := g.logText(t)
	for i := 0; i < 200 && strings.Count(lg, "ev=rpc conn=c1 ") < 12; i++ { // a line is written behind its answer
		time.Sleep(10 * time.Millisecond)
		lg = g.logText(t)
	}
	if n := strings.Count(lg, "ev=rpc conn=c1 "); n != 12 || strings.Contains(lg, mark) {
		t.Fatalf("%d rpc lines:\n%s", n, lg)
	}
}

var _ daemon.RPCConn = bare{}
