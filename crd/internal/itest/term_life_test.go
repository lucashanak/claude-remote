package itest

import (
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

const (
	termCanary = "ZZSECRET-kanarek-7391"
	// an Alt letter as a name, or a text given by argument
	termKeyArg = `send-keys .*(-l|-H| M-[^ ]( |$)| [^ ;-]( |$))`
)

// homeFiles reads everything the daemon may have written.
func homeFiles(t *testing.T, dir string) (text string, size int64) {
	t.Helper()
	var b strings.Builder
	must(t, filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if err == nil && d.Type().IsRegular() {
			c, _ := os.ReadFile(p)
			b.Write(c)
			b.WriteString(p)
			size += int64(len(c))
		}
		return nil
	}))
	return b.String(), size
}

// AC-5: what is typed, pasted and shown is in no file, argv, message of tmux or buffer; nothing grows with the keys.
func TestTermContentIsNowhere(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	p.print(termCanary)
	want := ""
	for _, r := range termCanary {
		a.keys(string(r))
		a.keys("\x1b" + string(r))
		want += string(r) + "\x1b" + string(r)
	}
	a.want(a.keys("\x03\x15"), "applied")
	a.want(a.keys(termCanary+"\r"), "applied")
	a.want(a.paste(termCanary), "applied")
	p.got(want + "\x03\x15" + termCanary + "\r" + termCanary)
	a.want(a.keys(termCanary+"\x1b[99;99X"), "refused:"+crp.EInUnsupport)
	a.renew()
	// the text is loaded, then the pane is gone
	testenv.HookTmux(t, g.rec, "paste-buffer", `n=$#; p=; for x in "$@"; do case "$p$x" in
*paste-buffer*%[0-9]*) x=$(printf %s "$x" | sed 's/\(paste-buffer.*\)%[0-9][0-9]*/\1%99999/') ;;
*paste-buffer) p=1 ;; 1%[0-9]*) x=%99999; p= ;; esac; set -- "$@" "$x"; done; shift $n`)
	a.want(a.keys(termCanary), "unknown:"+crp.EInPartial)
	testenv.HookTmux(t, g.rec, "paste-buffer", "")
	waitFor(t, 3*time.Second, "no buffer", func() bool { return g.tmux(t, "list-buffers") == "" })
	a.renew()
	calls := strings.Join(g.calls(), "\n")
	files, before := homeFiles(t, g.r.Home)
	msgs, _ := testenv.Tmux(t, g.sock, "show-messages")
	for name, text := range map[string]string{"argv": calls, "files": files, "stderr": g.d.stderr.String(), "messages of tmux": msgs} {
		if strings.Contains(text, termCanary) || strings.Contains(text, fmt.Sprintf("%x", termCanary)) {
			t.Fatalf("the content is in the %s", name)
		}
	}
	if m := regexp.MustCompile(termKeyArg).FindString(calls); m != "" {
		t.Fatalf("a printable key in an argv: %q", m)
	}
	for range 400 {
		a.keys("x")
	}
	a.want(a.keys("x"), "applied")
	if _, after := homeFiles(t, g.r.Home); after-before > 4096 {
		t.Fatalf("the files grew by %d B with 401 keys", after-before)
	}
}

// AC-5, N9: a daemon killed in the middle of a write leaves a buffer; the next one deletes it at its start, without an IN.
func TestTermBufferOfAKilledDaemon(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	g.tmux(t, "set-buffer", "-b", "cizi", "x")
	a := g.dial("android-1", link1).open("claude-server-a", 80, 24)
	a.want(a.keys("x"), "applied")
	g.tmux(t, "set-buffer", "-b", "crp-in-0123456789abcdef", termCanary)
	g.d.signal(syscall.SIGKILL)
	g.d.wait(5 * time.Second)
	d := startDaemon(t, g.r)
	waitFor(t, 5*time.Second, "the cleanup at the start", func() bool { return g.tmux(t, "list-buffers", "-F", "#{buffer_name}") == "cizi" })
	d.stop()
}

// AC-5: the cleanup of in.once does not take the buffer of a terminal that is just writing.
func TestTermBufferInFlight(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	g.claude(t, "claude-server-b", "exec %s")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	testenv.HookTmux(t, g.rec, "paste-buffer", "sleep 0.5")
	n := a.paste("vloženo")
	time.Sleep(100 * time.Millisecond)
	c.in("claude-server-b", 1, "zpráva\r")
	a.want(n, "applied")
	p.got("vloženo")
	waitFor(t, 10*time.Second, "the message", func() bool { st := ""; c.see(func() { st = c.inok[1] }); return st == "applied" })
}

// AC-6 for a small number of sessions, the whole of it with CRD_TERM_FULL=1: the tmux server lives through everything.
func TestTermServerSurvives(t *testing.T) {
	g := newTermRig(t)
	sessions := scaled(8, 60)
	testenv.NeedPTYs(t, 3*sessions)
	var panes []*sink
	for i := range sessions {
		panes = append(panes, g.pane(fmt.Sprintf("claude-server-%02d", i), "flood"))
	}
	pid, rss := testenv.TmuxPid(t, g.sock), statusKB(testenv.TmuxPid(t, g.sock), "VmRSS")
	alive := func(when string) {
		t.Helper()
		if now := testenv.TmuxPid(t, g.sock); now != pid {
			t.Fatalf("%s: the tmux server %d is %d", when, pid, now)
		}
		for i, p := range panes {
			was := fileText(p.dir, "count")
			waitFor(t, 20*time.Second, fmt.Sprintf("%s: output of pane %d", when, i), func() bool { return fileText(p.dir, "count") != was })
		}
	}
	c := g.dial("android-1", link1)
	for i := range min(sessions, 8) {
		c.open(fmt.Sprintf("claude-server-%02d", i), 80, 24, manual) // nobody ACKs any more
	}
	alive("without an ACK")
	g.d.signal(syscall.SIGSTOP)
	time.Sleep(scaled(4*time.Second, time.Minute))
	alive("the daemon stopped")
	g.d.signal(syscall.SIGCONT)
	for i := range scaled(20, 1000) {
		b := c.sub(fmt.Sprintf("claude-server-%02d", i%sessions), 80, 24)
		b.wait(10*time.Second, "the attach", func() bool { return b.state != "" })
		b.unsub()
	}
	alive("after the cycles")
	g.d.signal(syscall.SIGKILL)
	g.d.wait(5 * time.Second)
	waitFor(t, 2*time.Second, "no client after a kill of the daemon", func() bool { return len(g.clients()) == 0 })
	alive("after the kill")
	// Clients nobody reads cost tmux memory it frees when they end but keeps from the system until its malloc_trim. This does
	// not grow with the attaches or with the time stopped, and a plain tmux client does the same. Measured: up to 82 MiB.
	now := statusKB(pid, "VmRSS")
	t.Logf("the tmux server grew by %d KiB", now-rss)
	if now-rss > 128<<10 {
		t.Fatalf("the tmux server grew by %d KiB", now-rss)
	}
}

// AC-6: the operations of the crash in 10 §1 at once.
func TestTermChurn(t *testing.T) {
	g := newTermRig(t)
	for _, s := range []string{"claude-server-a", "claude-server-b", "claude-server-c"} {
		g.pane(s, "")
	}
	pid, rss := testenv.TmuxPid(t, g.sock), statusKB(testenv.TmuxPid(t, g.sock), "VmRSS")
	until := time.Now().Add(scaled(12*time.Second, 10*time.Minute))
	var wg sync.WaitGroup
	loop := func(f func(i int)) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; time.Now().Before(until); i++ {
				f(i)
			}
		}()
	}
	run := func(args ...string) { _, _ = testenv.Tmux(t, g.sock, args...) }
	c := g.dial("android-1", link1)
	loop(func(i int) { // attaches, sizes, forced images, keys
		a := c.sub([]string{"claude-server-a", "claude-server-b", "claude-server-c"}[i%3], 80, 24)
		time.Sleep(100 * time.Millisecond)
		a.size(80, 24, false)
		a.size(90+i%20, 24, false)
		a.keys("x")
		time.Sleep(100 * time.Millisecond)
	})
	loop(func(i int) { run("load-buffer", "-b", "b"+strconv.Itoa(i%5), "/etc/hostname") })
	loop(func(i int) {
		name := "tmp-" + strconv.Itoa(i)
		testenv.NewTmuxSession(t, g.sock, name)
		testenv.KillTmuxSession(t, g.sock, name)
	})
	loop(func(i int) {
		for _, x := range g.clients() {
			run("refresh-client", "-t", x.tty)
			if i%5 == 4 {
				run("detach-client", "-t", x.tty)
			}
		}
		time.Sleep(50 * time.Millisecond)
	})
	wg.Wait()
	if now := testenv.TmuxPid(t, g.sock); now != pid {
		t.Fatalf("the tmux server %d is %d", pid, now)
	}
	if now := statusKB(pid, "VmRSS"); now-rss > 64<<10 {
		t.Fatalf("the tmux server grew by %d KiB", now-rss)
	}
}

func statusKB(pid int, key string) int {
	b, _ := os.ReadFile(fmt.Sprintf("/proc/%d/status", pid))
	for _, l := range strings.Split(string(b), "\n") {
		if v, ok := strings.CutPrefix(l, key+":"); ok {
			n, _ := strconv.Atoi(strings.TrimSuffix(strings.TrimSpace(v), " kB"))
			return n
		}
	}
	return 0
}

// AC-9: the caps of attaches, the rate of SUBs, and everything is given back.
func TestTermCaps(t *testing.T) {
	g := newTermRig(t)
	testenv.NeedPTYs(t, 80)
	for i := range 20 {
		testenv.NewTmuxSession(t, g.sock, fmt.Sprintf("claude-server-%02d", i))
	}
	fds := func() int { e, _ := os.ReadDir(fmt.Sprintf("/proc/%d/fd", g.d.pid())); return len(e) }
	count := func(gs []*tgen) (attached, busy int) {
		for _, a := range gs {
			a.wait(10*time.Second, "an answer to the SUB", func() bool { return a.state != "" })
			a.see(func() {
				switch a.state {
				case "attached":
					attached++
				case "refused:" + crp.EBusy:
					busy++
				}
			})
		}
		return attached, busy
	}
	subs := func(c *termConn, from, n int) (gs []*tgen) {
		for i := range n {
			gs = append(gs, c.sub(fmt.Sprintf("claude-server-%02d", from+i), 80, 24))
		}
		return gs
	}
	round := func(att int64) {
		c, c2, c3 := g.dialAtt("android-1", link1, att), g.dialAtt("desktop-1", link2, att), g.dialAtt("desktop-2", "00000000000000cc", att)
		if at, busy := count(subs(c, 0, 12)); at != 8 || busy != 4 {
			t.Fatalf("one connection: %d attached, %d E_BUSY, want 8 and 4", at, busy)
		}
		at2, _ := count(subs(c2, 0, 8))
		at3, busy3 := count(subs(c3, 0, 4))
		if at2 != 8 || at3 != 0 || busy3 != 4 {
			t.Fatalf("the host: %d + %d attached (%d E_BUSY), want 8 + 0 (4)", at2, at3, busy3)
		}
		for _, x := range []*termConn{c, c2, c3} {
			for _, a := range x.gens {
				a.unsub()
			}
		}
		waitFor(t, 10*time.Second, "all clients gone", func() bool { return g.ownCount() == 0 })
		// SUBs in a row: at most 10 attaches a second
		time.Sleep(1200 * time.Millisecond)
		was, t0 := g.count("attach-session"), time.Now()
		var last *tgen
		for range scaled(60, 1000) {
			last = c.sub("claude-server-00", 80, 24)
			time.Sleep(40 * time.Millisecond) // time enough for an attach to begin
			last.unsub()
		}
		last = c.sub("claude-server-01", 80, 24)
		last.painted(1, 10*time.Second)
		if made, most := g.count("attach-session")-was, 11+int(10*time.Since(t0).Seconds()); made > most {
			t.Fatalf("%d attaches in %v", made, time.Since(t0))
		}
		last.unsub()
		waitFor(t, 10*time.Second, "all clients gone", func() bool { return g.ownCount() == 0 })
		time.Sleep(500 * time.Millisecond)
	}
	// the Go runtime keeps its threads and part of its memory: the second round must not need more than the first left
	round(1)
	fd, th, rss := fds(), statusKB(g.d.pid(), "Threads"), statusKB(g.d.pid(), "VmRSS")
	round(2)
	if f, h, r := fds(), statusKB(g.d.pid(), "Threads"), statusKB(g.d.pid(), "VmRSS"); f > fd+1 || h > th*11/10+3 || r > rss*11/10+4096 {
		t.Fatalf("fd %d, threads %d, rss %d KiB after a second round, %d, %d, %d after the first", f, h, r, fd, th, rss)
	}
	if hwm := statusKB(g.d.pid(), "VmHWM"); hwm > 192<<10 {
		t.Fatalf("peak %d KiB", hwm)
	}
}

// AC-10: the end of the daemon in the middle of typing: the running write is answered, the clients go, the panes live.
func TestTermEndOfTheDaemon(t *testing.T) {
	for _, how := range []string{crp.EShutdown, crp.EOff, "kill"} {
		t.Run(how, func(t *testing.T) {
			g := newTermRig(t)
			p := g.pane("claude-server-a", "")
			c := g.dial("android-1", link1)
			a := c.open("claude-server-a", 80, 24)
			before := g.sessions()
			testenv.HookTmux(t, g.rec, "load-buffer", "sleep 0.8")
			running := a.keys("x")
			waitFor(t, 3*time.Second, "the write", func() bool { return g.count("load-buffer") > 0 })
			waiting := a.keys("\r")
			time.Sleep(50 * time.Millisecond)
			off := filepath.Join(g.r.Home, ".claude-remote", "crd.off")
			switch how {
			case crp.EShutdown:
				g.d.signal(syscall.SIGTERM)
			case crp.EOff:
				must(t, os.WriteFile(off, nil, 0o600))
			default:
				g.d.signal(syscall.SIGKILL)
			}
			if how != "kill" {
				a.want(running, "applied")
				a.want(waiting, "refused:"+how)
				a.wantEnd("refused:" + how)
				c.wantBye(how)
				p.got("x")
			}
			waitFor(t, 2*time.Second, "no client", func() bool { return len(g.clients()) == 0 })
			time.Sleep(time.Second)
			if raw := p.raw(); raw != "x" && raw != "" {
				t.Fatalf("the pane got %q", raw)
			}
			if now := g.sessions(); now != before {
				t.Fatalf("sessions\n%s\nwere\n%s", now, before)
			}
		})
	}
}

// 4.8: crd-term.off ends the terminals within a second and leaves the rest; without it they are back.
func TestTermOffFile(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	off := filepath.Join(g.r.Home, ".claude-remote", "crd-term.off")
	t0 := time.Now()
	must(t, os.WriteFile(off, nil, 0o600))
	a.wantEnd("refused:" + crp.EOff)
	if d := time.Since(t0); d > 1500*time.Millisecond {
		t.Fatalf("off after %v", d)
	}
	waitFor(t, 2*time.Second, "no client", func() bool { return g.ownCount() == 0 })
	c.sub("claude-server-a", 80, 24).wantEnd("refused:" + crp.EOff)
	c.send(crp.PING, crp.Obj{"t": int64(1)}, nil)
	waitFor(t, 2*time.Second, "PONG on the same connection", func() bool { n := 0; c.see(func() { n = c.pong }); return n == 1 })
	must(t, testenv.SafeRemoveAll(off))
	time.Sleep(1500 * time.Millisecond)
	b := c.open("claude-server-a", 80, 24)
	b.want(b.keys("x"), "applied")
	p.got("x")
}

// AC-10: an attach nobody types into lives on (a Pdeathsig would end it with its thread).
func TestTermIdleAttach(t *testing.T) {
	g := newTermRig(t)
	p := g.pane("claude-server-a", "")
	c := g.dial("android-1", link1)
	a := c.open("claude-server-a", 80, 24)
	pid := g.own().pid
	until := time.Now().Add(scaled(8*time.Second, time.Hour))
	for i := 1; time.Now().Before(until); i++ { // threads come and go
		b := c.sub("keep", 80, 24)
		b.wait(10*time.Second, "the attach", func() bool { return b.state != "" })
		b.unsub()
		time.Sleep(500 * time.Millisecond)
	}
	waitFor(t, 5*time.Second, "one client", func() bool { return g.ownCount() == 1 })
	if g.own().pid != pid {
		t.Fatal("another client")
	}
	a.want(a.keys("x"), "applied")
	p.got("x")
}

// 4.2 bod 1: without -E an attach takes SSH_AUTH_SOCK out of the session.
func TestTermKeepsTheEnvironment(t *testing.T) {
	g := newTermRig(t)
	g.pane("claude-server-a", "")
	g.tmux(t, "set-environment", "-t", "=claude-server-a", "SSH_AUTH_SOCK", "/x/agent")
	g.dial("android-1", link1).open("claude-server-a", 80, 24)
	if v := g.tmux(t, "show-environment", "-t", "=claude-server-a", "SSH_AUTH_SOCK"); v != "SSH_AUTH_SOCK=/x/agent" {
		t.Fatal(v)
	}
}

// AC-11: no core of the daemon, and /proc still shows it to the installer and to these tests.
func TestTermNoCore(t *testing.T) {
	g := newTermRig(t)
	proc := fmt.Sprintf("/proc/%d/", g.d.pid())
	b, err := os.ReadFile(proc + "limits")
	must(t, err)
	if !regexp.MustCompile(`(?m)^Max core file size +0 +0 `).Match(b) {
		t.Fatalf("limits:\n%s", b)
	}
	if _, err := os.Readlink(proc + "exe"); err != nil {
		t.Fatal(err)
	}
	if env, err := os.ReadFile(proc + "environ"); err != nil || !strings.Contains(string(env), testenv.Tag()) {
		t.Fatal("environ is not readable", err)
	}
}

// U6: messages of the chat and keys of another device never mix, also when the session is renamed on the way.
func TestTermAndMessages(t *testing.T) {
	g := newTermRig(t)
	dir := g.claude(t, "claude-server-a", "exec %s")
	c, d := g.dial("android-1", link1), g.dial("desktop-1", link2)
	b := d.open("claude-server-a", 120, 40)
	stop, done := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; ; i++ {
			select {
			case <-stop:
				return
			default:
			}
			if i%7 == 6 {
				b.result(b.keys("\x1b"))
			} else {
				b.result(b.keys("psano\r"))
			}
		}
	}()
	n, sid := scaled(12, 1000), "claude-server-a"
	var want []string
	for i := 1; i <= n; i++ {
		if i == n/2 {
			g.tmux(t, "rename-session", "-t", "=claude-server-a", "claude-server-z")
			sid = "claude-server-z"
		}
		text := fmt.Sprintf("zpráva %d", i)
		c.in(sid, int64(i), text+"\r")
		st := ""
		waitFor(t, 15*time.Second, "INACK", func() bool { c.see(func() { st = c.inok[int64(i)] }); return st != "" })
		if st == "applied" {
			want = append(want, strconv.Quote(text))
		} else if !strings.HasPrefix(st, "refused:") {
			t.Fatalf("message %d: %s", i, st)
		}
	}
	close(stop)
	<-done
	var got []string
	for _, l := range strings.Fields(strings.ReplaceAll(fileText(dir, "sent"), " ", "_")) {
		if l != `"psano"` {
			got = append(got, strings.ReplaceAll(l, "_", " "))
		}
	}
	if !slices.Equal(got, want) || len(want) < n/2 {
		t.Fatalf("sent besides the keys\n%q\nwant\n%q", got, want)
	}
}

// U7: a panic in any goroutine of a terminal ends that attach alone; the second one shuts the session out until the
// daemon starts again. Its value is in no log. The seam is CRD_TEST_TERM_PANIC=<goroutine>:<sid>, in test mode only.
func TestTermPanics(t *testing.T) {
	for _, where := range []string{"reader", "parser", "writer", "watcher"} {
		t.Run(where, func(t *testing.T) {
			g := newTermRig(t, "CRD_TEST_TERM_PANIC="+where+":claude-server-x")
			g.pane("claude-server-x", "")
			dir := g.claude(t, "claude-server-a", "exec %s")
			c := g.dial("android-1", link1)
			b := c.open("claude-server-a", 120, 40)
			for i := range 2 {
				x := c.sub("claude-server-x", 80, 24)
				x.wait(5*time.Second, "an image or the end", func() bool { return x.acked > 0 || strings.HasPrefix(x.state, "refused") })
				x.keys("x")
				if st := x.ended(5 * time.Second); st != "refused:"+crp.ETermFault {
					t.Fatalf("panic %d: %s (without the seam CRD_TEST_TERM_PANIC the gen lives on)", i+1, st)
				}
			}
			// not by the calls of tmux: the client whose reader panicked at once writes its line in the recorder later, or never
			x := c.sub("claude-server-x", 80, 24)
			x.wantEnd("refused:" + crp.ETermFault)
			c.see(func() {
				if x.attached {
					t.Fatal("a session in quarantine was attached")
				}
			})
			b.want(b.keys("y\r"), "applied")
			c.in("claude-server-a", 1, "zpráva\r")
			waitFor(t, 10*time.Second, "the message", func() bool { return strings.Contains(fileText(dir, "sent"), "zpráva") })
			if lg := g.d.log() + g.d.stderr.String(); strings.Contains(lg, "KANAREK-panika") || !strings.Contains(lg, "panic") {
				t.Fatalf("the log of a panic:\n%s", lg)
			}
		})
	}
}

// AC-6: one attach after another, 10 000 of them with CRD_TERM_FULL=1: the same server, no client left.
func TestTermAttaches(t *testing.T) {
	g := newTermRig(t)
	testenv.NewTmuxSession(t, g.sock, "claude-server-a")
	c := g.dial("android-1", link1)
	pid := testenv.TmuxPid(t, g.sock)
	for range scaled(15, 10000) {
		a := c.sub("claude-server-a", 80, 24)
		a.painted(1, 10*time.Second)
		a.unsub()
	}
	if testenv.TmuxPid(t, g.sock) != pid {
		t.Fatal("another tmux server")
	}
	waitFor(t, 5*time.Second, "no client", func() bool { return g.ownCount() == 0 })
}
