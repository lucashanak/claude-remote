package itest

import (
	"bytes"
	"encoding/hex"
	"fmt"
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
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The harness of the term.pty tests (batch B7, 12 §7). Everything goes over the daemon's socket on a private tmux; the
// tests know the wire (12 §2, vectors 51-64) and tmux, nothing of package term. A termConn also watches every frame of
// the daemon and fails the test at the first one that breaks the wire's promises, whatever the test is about.

// Until package term is linked in, every test here fails with this line and no other.
const noProvider = "no provider of term.pty: WELCOME does not offer it"

// termFull runs the long forms (10 000 attaches, 100 000 inputs, 60 s stops, 10 min of churn): the acceptance on the box.
var termFull = os.Getenv("CRD_TERM_FULL") == "1"

func scaled[T any](short, full T) T {
	if termFull {
		return full
	}
	return short
}

func init() {
	needTmuxLock = true
	if dir := os.Getenv("ITEST_TERM_PANE"); dir != "" {
		termPane(dir, os.Getenv("ITEST_TERM_MODE"))
	}
}

// termPane is the program of a pane: it writes what it reads into `in` ("<ns> <hex>", one line a read) and prints what
// the test appends to `out`. Mode flood: it prints numbered lines as fast as it can until it reads Ctrl-C. Mode tick: 22 rows
// that stay, and below them a counter in lines it inserts as fast as it can (tmux wraps those in marks of sync). Mode wide:
// the 22 rows, and below them characters tmux makes wide, each of which makes it forget the terminal.
func termPane(dir, mode string) {
	in, _ := os.OpenFile(filepath.Join(dir, "in"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	stop := make(chan struct{})
	go func() {
		f, _ := os.OpenFile(filepath.Join(dir, "out"), os.O_CREATE|os.O_RDONLY, 0o600)
		buf := make([]byte, 65536)
		for {
			if n, _ := f.Read(buf); n > 0 {
				if _, err := os.Stdout.Write(buf[:n]); err != nil {
					os.Exit(0)
				}
				continue
			}
			time.Sleep(3 * time.Millisecond)
		}
	}()
	if mode == "flood" {
		go func() {
			for i := 0; ; i++ {
				select {
				case <-stop:
					_ = os.WriteFile(filepath.Join(dir, "stopped"), nil, 0o600)
					return
				default:
				}
				if _, err := fmt.Printf("flood %09d %s\r\n", i, strings.Repeat("x", 60)); err != nil {
					os.Exit(0)
				}
				if i%500 == 0 {
					_ = os.WriteFile(filepath.Join(dir, "count"), []byte(strconv.Itoa(i)), 0o600)
				}
			}
		}()
	}
	if mode == "tick" || mode == "wide" {
		go func() {
			for i := 1; i <= 22; i++ {
				fmt.Printf("\x1b[%d;1HRADEK-%02d-", i, i)
			}
			for mode == "wide" {
				if _, err := os.Stdout.WriteString("\x1b[24;5H\u26a0\ufe0f\x1b[25;5H\U0001f44d\U0001f3fd"); err != nil {
					os.Exit(0)
				}
				time.Sleep(20 * time.Millisecond)
			}
			for i := 0; ; i++ {
				if _, err := fmt.Printf("\x1b[23;1H\x1b[L%d", i); err != nil {
					os.Exit(0)
				}
			}
		}()
	}
	_ = os.WriteFile(filepath.Join(dir, "ready"), nil, 0o600)
	buf := make([]byte, 65536)
	for once := false; ; {
		n, err := os.Stdin.Read(buf)
		if n <= 0 || err != nil {
			os.Exit(0)
		}
		fmt.Fprintf(in, "%d %x\n", time.Now().UnixNano(), buf[:n])
		if !once && bytes.IndexByte(buf[:n], 3) >= 0 {
			once = true
			close(stop)
		}
	}
}

// sink is a pane that runs termPane.
type sink struct {
	t   *testing.T
	dir string
}

type sinkRead struct {
	at time.Time
	b  []byte
}

func (s *sink) reads() (out []sinkRead) {
	for _, l := range strings.Split(fileText(s.dir, "in"), "\n") {
		if at, h, ok := strings.Cut(l, " "); ok {
			ns, _ := strconv.ParseInt(at, 10, 64)
			b, _ := hex.DecodeString(h)
			out = append(out, sinkRead{time.Unix(0, ns), b})
		}
	}
	return out
}

func (s *sink) raw() string {
	var b []byte
	for _, r := range s.reads() {
		b = append(b, r.b...)
	}
	return string(b)
}

// print makes the pane print text.
func (s *sink) print(text string) {
	s.t.Helper()
	// the pane's program may not have made the file yet
	f, err := os.OpenFile(filepath.Join(s.dir, "out"), os.O_WRONLY|os.O_APPEND|os.O_CREATE, 0o600)
	must(s.t, err)
	_, err = f.WriteString(text)
	must(s.t, err)
	f.Close()
}

// got waits until the pane has read exactly want, and that nothing comes behind it.
func (s *sink) got(want string) {
	s.t.Helper()
	until := time.Now().Add(5 * time.Second)
	for s.raw() != want && time.Now().Before(until) {
		time.Sleep(5 * time.Millisecond)
	}
	time.Sleep(50 * time.Millisecond)
	if raw := s.raw(); raw != want {
		at := 0
		for at < min(len(raw), len(want)) && raw[at] == want[at] {
			at++
		}
		s.t.Fatalf("the pane got %d B, want %d; from byte %d\n%.200q\nwant\n%.200q", len(raw), len(want), at, raw[at:], want[at:])
	}
}

func (s *sink) empty() { s.t.Helper(); s.got("") }

// termRig is a private tmux, a daemon that offers term.pty and the recorder of the daemon's tmux calls.
type termRig struct {
	*tmuxRig
	t     *testing.T
	outer string // a second private tmux: PTYs for the clients of Stage A, and the emulator
}

func newTermRig(t *testing.T, env ...string) *termRig {
	t.Helper()
	testenv.NeedPTYs(t, 40)
	g := &termRig{tmuxRig: newTmuxRig(t, []string{"keep"}, env...), t: t}
	c := dial(t, g.r, client.Hello("probe", "00000000000000aa", 1, []string{crp.FeatTermPty}, nil))
	c.nc.Close()
	if !slices.Contains(featsOf(c.c.First), crp.FeatTermPty) {
		t.Fatal(noProvider)
	}
	return g
}

// pane makes the session name with a sink in it.
func (g *termRig) pane(name, mode string) *sink {
	g.t.Helper()
	testenv.NewTmuxSession(g.t, g.sock, name)
	return g.fill("="+name+":", mode)
}

// fill puts a sink into the pane target.
func (g *termRig) fill(target, mode string) *sink {
	g.t.Helper()
	dir, err := os.MkdirTemp(g.r.Dir, "p")
	must(g.t, err)
	g.tmux(g.t, "respawn-pane", "-k", "-t", target,
		"stty raw -echo; exec env ITEST_TERM_PANE="+dir+" ITEST_TERM_MODE="+mode+" "+self(g.t))
	waitFor(g.t, 20*time.Second, "the pane", func() bool { _, err := os.Stat(filepath.Join(dir, "ready")); return err == nil })
	return &sink{g.t, dir}
}

type tmuxClient struct {
	tty, session, table string
	pid                 int
	ours                bool // a child of the daemon
}

func (g *termRig) clients() (out []tmuxClient) {
	s, err := testenv.Tmux(g.t, g.sock, "list-clients", "-F", "#{client_tty}|#{client_pid}|#{client_key_table}|#{client_session}")
	if err != nil {
		return nil
	}
	for _, l := range strings.Split(strings.TrimSpace(s), "\n") {
		f := strings.SplitN(l, "|", 4)
		if len(f) == 4 {
			pid, _ := strconv.Atoi(f[1])
			out = append(out, tmuxClient{f[0], f[3], f[2], pid, ppid(pid) == g.d.pid()})
		}
	}
	return out
}

func ppid(pid int) int {
	b, _ := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	f := strings.Fields(string(b[bytes.LastIndexByte(b, ')')+1:]))
	if len(f) < 2 {
		return 0
	}
	n, _ := strconv.Atoi(f[1])
	return n
}

// own is the daemon's only tmux client.
func (g *termRig) own() tmuxClient {
	g.t.Helper()
	var mine []tmuxClient
	for _, c := range g.clients() {
		if c.ours {
			mine = append(mine, c)
		}
	}
	if len(mine) != 1 {
		g.t.Fatalf("%d clients of the daemon, want 1: %v", len(mine), g.clients())
	}
	return mine[0]
}

func (g *termRig) ownCount() (n int) {
	for _, c := range g.clients() {
		if c.ours {
			n++
		}
	}
	return n
}

func (g *termRig) sessions() string {
	return g.tmux(g.t, "list-sessions", "-F", "#{session_id} #{session_name} #{session_windows}")
}

func (g *termRig) window(sid string) string {
	return g.tmux(g.t, "display-message", "-p", "-t", "="+sid+":", "#{window_width}x#{window_height}")
}

func (g *termRig) count(word string) (n int) {
	for _, l := range g.calls() {
		if strings.Contains(l, word) {
			n++
		}
	}
	return n
}

// freeze stops the private tmux server and returns what wakes it.
func (g *termRig) freeze() func() {
	pid := testenv.TmuxPid(g.t, g.sock)
	testenv.Signal(g.t, pid, syscall.SIGSTOP)
	var once sync.Once
	wake := func() { once.Do(func() { testenv.Signal(g.t, pid, syscall.SIGCONT) }) }
	g.t.Cleanup(wake)
	return wake
}

// screen makes a cols x rows pane in the outer tmux running cmd, and returns its target.
func (g *termRig) screen(cols, rows int, cmd string) string {
	g.t.Helper()
	if g.outer == "" {
		g.outer = filepath.Join(g.r.Dir, "o")
		testenv.StartTmux(g.t, g.outer, "keep")
		testenv.TmuxConf(g.t, g.outer, "set -g status off", "set -g remain-on-exit on")
	}
	testenv.TmuxConf(g.t, g.outer, fmt.Sprintf("set -g default-size %dx%d", cols, rows))
	name := fmt.Sprintf("s%d", time.Now().UnixNano())
	testenv.NewTmuxSession(g.t, g.outer, name)
	if out, err := testenv.Tmux(g.t, g.outer, "respawn-pane", "-k", "-t", "="+name+":", cmd); err != nil {
		g.t.Fatal(err, out)
	}
	return "=" + name + ":"
}

// stageA attaches a tmux client as the app does over SSH; it returns its target in the outer tmux and its tty.
func (g *termRig) stageA(sid string, cols, rows int) (target, tty string) {
	g.t.Helper()
	before := g.clients()
	target = g.screen(cols, rows, "exec env -u TMUX -u TMUX_PANE tmux -S "+g.sock+" attach-session -t '="+sid+"'")
	waitFor(g.t, 10*time.Second, "the client of Stage A", func() bool {
		for _, c := range g.clients() {
			if !c.ours && !slices.ContainsFunc(before, func(b tmuxClient) bool { return b.tty == c.tty }) {
				tty = c.tty
			}
		}
		return tty != ""
	})
	return target, tty
}

// rendered is the screen an emulator of cols x rows shows after out.
func (g *termRig) rendered(out string, cols, rows int) string {
	g.t.Helper()
	f := filepath.Join(g.r.Dir, fmt.Sprintf("e%d", time.Now().UnixNano()))
	must(g.t, os.WriteFile(f, []byte(out), 0o600))
	target := g.screen(cols, rows, "stty raw -echo; cat "+f+"; touch "+f+".done; exec sleep 3600")
	waitFor(g.t, 10*time.Second, "the emulator", func() bool { _, err := os.Stat(f + ".done"); return err == nil })
	time.Sleep(150 * time.Millisecond)
	s, err := testenv.Tmux(g.t, g.outer, "capture-pane", "-p", "-t", target)
	must(g.t, err)
	return s
}

// termConn is a connection with a reader of its own.
type termConn struct {
	*tconn
	g    *termRig
	link string
	mu   sync.Mutex
	gen  int64
	gens map[int64]*tgen
	bye  string
	gone bool
	bad  []string
	inok map[int64]string // INACK
	pong int
}

func (g *termRig) dial(dev, link string) *termConn { return g.dialAtt(dev, link, 1) }

func (g *termRig) dialAtt(dev, link string, att int64) *termConn {
	g.t.Helper()
	c := &termConn{g: g, link: link, gens: map[int64]*tgen{}, inok: map[int64]string{},
		tconn: dial(g.t, g.r, client.Hello(dev, link, att, []string{crp.FeatInOnce, crp.FeatTermPty}, nil))}
	_ = c.nc.SetDeadline(time.Time{})
	ended := make(chan struct{})
	go func() {
		defer close(ended)
		for {
			f, err := c.c.Next()
			c.mu.Lock()
			if err != nil {
				c.gone = true
				c.mu.Unlock()
				return
			}
			c.take(f)
			c.mu.Unlock()
		}
	}()
	g.t.Cleanup(func() {
		c.nc.Close()
		<-ended
		for _, b := range c.bad {
			g.t.Error("the daemon broke the wire:", b)
		}
	})
	return c
}

// image is one whole image: out[start:end], end -1 = not painted yet.
type image struct {
	start, end    int64
	redraw, renew bool
	at, painted   time.Time
}

type tgen struct {
	c          *termConn
	sid        string
	gen        int64
	cols, rows int
	manual     bool // the test ACKs, not the reader
	link       *slowLink
	state      string
	stateAt    time.Time
	attached   bool // it had a client of tmux
	out        []byte
	imgs       []image
	acked      int64
	n, owed    int64
	res        map[int64]string
	lastOut    time.Time
}

// slowLink delays the ACKs as a line of rate bytes a second and a round trip would.
type slowLink struct {
	rate int
	rtt  time.Duration
	busy time.Time
}

func (c *termConn) fail(format string, a ...any) {
	if len(c.bad) < 5 {
		c.bad = append(c.bad, fmt.Sprintf(format, a...))
	}
}

var syncMarks = []string{"\x1b[?2026h", "\x1b[?2026l", "\x1bP=1s\x1b\\", "\x1bP=2s\x1b\\"}

// take is what the wire promises (12 §2, 15), checked frame by frame (c.mu held).
func (c *termConn) take(f crp.Frame) {
	id, _ := crp.Int(f.Header, "gen")
	g := c.gens[id]
	h := f.Header
	str := func(k string) string { s, _ := crp.Str(h, k); return s }
	has := func(k string) bool { b, _ := h[k].(bool); return b }
	switch f.Type {
	case crp.BYE:
		c.bye = str("code")
		return
	case crp.PONG:
		c.pong++
		return
	case crp.INACK:
		n, _ := crp.Int(h, "iseq")
		c.inok[n] = strings.TrimSuffix(str("st")+":"+str("code"), ":")
		return
	case crp.TSTATE, crp.TOUT, crp.TINACK:
	default:
		return
	}
	if g == nil {
		c.fail("%s of gen %d that was never subscribed", f.Type.Name(), id)
		return
	}
	if str("sid") != g.sid {
		c.fail("%s of gen %d with another sid", f.Type.Name(), id)
	}
	ended := g.state != "" && g.state != "attached"
	switch f.Type {
	case crp.TSTATE:
		st, reason := str("state"), str("reason")
		if ended || (g.state == "attached" && st == "attached") {
			c.fail("TSTATE %s after %s", st, g.state)
		}
		if (st == "attached") != (reason == "") || !slices.Contains([]string{"attached", "refused", "gone", "detached"}, st) {
			c.fail("TSTATE %v", h)
		}
		g.state, g.stateAt = strings.TrimSuffix(st+":"+reason, ":"), time.Now()
		g.attached = g.attached || st == "attached"
	case crp.TINACK:
		from, _ := crp.Int(h, "from")
		n, _ := crp.Int(h, "n")
		if from != g.owed+1 || n < from || n > g.n {
			c.fail("TINACK %d..%d behind %d of %d", from, n, g.owed, g.n)
		}
		st, code := str("st"), str("code")
		if (st == "applied") != (code == "") || !slices.Contains([]string{"applied", "refused", "unknown"}, st) {
			c.fail("TINACK %v", h)
		}
		for i := from; i <= n; i++ {
			g.res[i] = strings.TrimSuffix(st+":"+code, ":")
		}
		g.owed = n
	case crp.TOUT:
		if ended {
			return // queued before the end: a TSTATE overtakes output in the writer (15 O6), the client drops it
		}
		o, _ := crp.Int(h, "o")
		at := int64(len(g.out))
		if g.state != "attached" {
			c.fail("TOUT in state %q", g.state)
		}
		if len(f.Blob) == 0 || len(f.Blob) > crp.MaxTermBlob || o != at+int64(len(f.Blob)) {
			c.fail("TOUT of %d B at %d with o=%d", len(f.Blob), at, o)
		}
		if o-g.acked > 48<<10 {
			c.fail("%d B without an ACK, the window is 48 KiB", o-g.acked)
		}
		if has("renew") && !has("redraw") {
			c.fail("renew without redraw")
		}
		if at == 0 && (has("redraw") || has("renew")) {
			c.fail("the first image carries redraw")
		}
		now := time.Now()
		if at == 0 || has("redraw") {
			g.imgs = append(g.imgs, image{at, -1, has("redraw"), has("renew"), now, time.Time{}})
		}
		g.out, g.lastOut = append(g.out, f.Blob...), now
		if has("painted") {
			if i := &g.imgs[len(g.imgs)-1]; i.end >= 0 {
				c.fail("painted twice for one image")
			} else {
				i.end, i.painted = o, now
			}
		}
		for _, m := range syncMarks {
			if bytes.Contains(g.out[max(0, int(at)-len(m)):], []byte(m)) {
				c.fail("a sync marker %q in the output", m)
			}
		}
		if g.link != nil {
			l := g.link
			if l.busy.Before(now) {
				l.busy = now
			}
			l.busy = l.busy.Add(time.Duration(len(f.Blob)) * time.Second / time.Duration(l.rate))
			time.AfterFunc(time.Until(l.busy)+l.rtt, func() { c.mu.Lock(); defer c.mu.Unlock(); g.ackLocked(o) })
		} else if !g.manual {
			g.ackLocked(o)
		}
	}
}

func (g *tgen) ackLocked(o int64) {
	if o <= g.acked || g.c.gone {
		return
	}
	g.acked = o
	_ = g.c.c.Send(crp.NewFrame(crp.ACK, crp.Obj{"acks": crp.Obj{crp.FeatTermPty: crp.Obj{g.sid: crp.Obj{"gen": g.gen, "o": o}}}}, nil))
}

// see runs f under the lock of the reader.
func (c *termConn) see(f func()) { c.mu.Lock(); defer c.mu.Unlock(); f() }

type subOpt func(h crp.Obj, g *tgen)

func quiet(h crp.Obj, _ *tgen)  { h["quiet"] = true }
func manual(_ crp.Obj, g *tgen) { g.manual = true }
func marker(m string) subOpt    { return func(h crp.Obj, _ *tgen) { h["marker"] = m } }
func slow(rate int) subOpt {
	return func(_ crp.Obj, g *tgen) { g.link = &slowLink{rate: rate, rtt: 60 * time.Millisecond} }
}

func (c *termConn) sub(sid string, cols, rows int, opts ...subOpt) *tgen {
	c.t.Helper()
	c.mu.Lock()
	c.gen++
	g := &tgen{c: c, sid: sid, gen: c.gen, cols: cols, rows: rows, res: map[int64]string{}}
	h := crp.Obj{"st": crp.FeatTermPty, "sid": sid, "gen": g.gen, "cols": int64(cols), "rows": int64(rows), "marker": "itest-" + c.link}
	for _, o := range opts {
		o(h, g)
	}
	c.gens[g.gen] = g
	c.mu.Unlock()
	c.send(crp.SUB, h, nil)
	return g
}

func (g *tgen) wait(d time.Duration, what string, cond func() bool) {
	g.c.t.Helper()
	until := time.Now().Add(d)
	for {
		ok, why := false, ""
		g.c.see(func() {
			ok = cond()
			why = fmt.Sprintf("state=%q images=%d out=%d acked=%d n=%d owed=%d last=%q bye=%q gone=%v", g.state, len(g.imgs), len(g.out),
				g.acked, g.n, g.owed, g.res[g.owed], g.c.bye, g.c.gone)
		})
		if ok {
			return
		}
		if time.Now().After(until) {
			g.c.t.Fatalf("timed out after %v: %s (%s)", d, what, why)
		}
		time.Sleep(2 * time.Millisecond)
	}
}

func (g *tgen) images() (n int) { g.c.see(func() { n = len(g.imgs) }); return n }

// painted waits until the k-th image (from 1) is whole. With manual it ACKs what comes before that image: the daemon
// draws a new one only when all it sent is ACKed.
func (g *tgen) painted(k int, d time.Duration) (im image) {
	g.c.t.Helper()
	g.wait(d, fmt.Sprintf("image %d", k), func() bool {
		if len(g.imgs) >= k && g.imgs[k-1].end >= 0 {
			im = g.imgs[k-1]
			return true
		}
		if g.manual && len(g.imgs) > 0 && len(g.imgs) < k {
			g.ackLocked(int64(len(g.out)))
		}
		return false
	})
	return im
}

// ended waits for the TSTATE that ends the gen.
func (g *tgen) ended(d time.Duration) (st string) {
	g.c.t.Helper()
	g.wait(d, "the end of the gen", func() bool { st = g.state; return st != "" && st != "attached" })
	return st
}

func (g *tgen) wantEnd(want string) {
	g.c.t.Helper()
	if got := g.ended(6 * time.Second); got != want {
		g.c.t.Fatalf("TSTATE %s, want %s\n%s", got, want, g.c.g.d.log())
	}
}

func (g *tgen) ack() { g.c.see(func() { g.ackLocked(int64(len(g.out))) }) }

// open subscribes and returns when the terminal can be typed into.
func (c *termConn) open(sid string, cols, rows int, opts ...subOpt) *tgen {
	c.t.Helper()
	g := c.sub(sid, cols, rows, opts...)
	im := g.painted(1, 5*time.Second)
	if g.manual {
		g.ack()
	}
	g.wait(10*time.Second, "the ACK of the first image", func() bool { return g.acked >= im.end })
	return g
}

func (g *tgen) unsub() {
	g.c.send(crp.UNSUB, crp.Obj{"st": crp.FeatTermPty, "sid": g.sid, "gen": g.gen}, nil)
}

func (g *tgen) size(cols, rows int, renew bool) {
	h := crp.Obj{"sid": g.sid, "gen": g.gen, "cols": int64(cols), "rows": int64(rows)}
	if renew {
		h["renew"] = true
	}
	g.c.send(crp.TSIZE, h, nil)
}

// redraw asks for a new image and waits until it is whole; with manual it is not ACKed.
func (g *tgen) redraw() image {
	g.c.t.Helper()
	n := g.images()
	g.size(g.cols, g.rows, false)
	return g.painted(n+1, 4*time.Second)
}

// renew lets the input run again: all TINACKs, TSIZE renew, its image, the ACK.
func (g *tgen) renew() {
	g.c.t.Helper()
	g.wait(10*time.Second, "every TINACK", func() bool { return g.owed == g.n })
	n := g.images()
	g.size(g.cols, g.rows, true)
	g.wait(6*time.Second, "an image with renew", func() bool {
		for _, im := range g.imgs[n:] {
			if im.renew && im.end >= 0 && g.acked >= im.end {
				return true
			}
		}
		if g.manual {
			g.ackLocked(int64(len(g.out)))
		}
		return false
	})
}

// tin sends one TIN and returns its n.
func (g *tgen) tin(k, blob string, more bool, exp time.Duration) (n int64) {
	g.c.t.Helper()
	g.c.see(func() { g.n++; n = g.n })
	g.tinN(n, k, blob, more, exp)
	return n
}

func (g *tgen) tinN(n int64, k, blob string, more bool, exp time.Duration) {
	g.c.t.Helper()
	h := crp.Obj{"sid": g.sid, "gen": g.gen, "n": n, "k": k, "exp": time.Now().Add(exp).UnixMilli()}
	if more {
		h["more"] = true
	}
	g.c.send(crp.TIN, h, []byte(blob))
}

func (g *tgen) keys(s string) int64  { g.c.t.Helper(); return g.tin("k", s, false, 5*time.Second) }
func (g *tgen) mouse(s string) int64 { g.c.t.Helper(); return g.tin("m", s, false, 5*time.Second) }

// paste sends s in pieces of 16 KiB and returns the n of the last.
func (g *tgen) paste(s string) (n int64) {
	g.c.t.Helper()
	for len(s) > crp.MaxTermBlob {
		g.tin("p", s[:crp.MaxTermBlob], true, 5*time.Second)
		s = s[crp.MaxTermBlob:]
	}
	return g.tin("p", s, false, 5*time.Second)
}

func (g *tgen) result(n int64) (st string) {
	g.c.t.Helper()
	g.wait(12*time.Second, fmt.Sprintf("TINACK of %d", n), func() bool { st = g.res[n]; return st != "" })
	return st
}

func (g *tgen) want(n int64, want ...string) {
	g.c.t.Helper()
	if got := g.result(n); !slices.Contains(want, got) {
		g.c.t.Fatalf("TIN %d: %s, want %v", n, got, want)
	}
}

func (g *tgen) output() (s string) { g.c.see(func() { s = string(g.out) }); return s }

func (c *termConn) wantBye(code string) {
	c.t.Helper()
	got := ""
	waitFor(c.t, 5*time.Second, "BYE "+code, func() bool { c.see(func() { got = c.bye }); return got != "" })
	if got != code {
		c.t.Fatalf("BYE %s, want %s", got, code)
	}
}
