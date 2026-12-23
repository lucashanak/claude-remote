package itest

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/client"
	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func init() { needTmuxLock = true }

// claudeTUI is the claude of these tests: the input box of Claude Code, its bracketed paste, Enter and Escape. In dir
// it appends to `raw` what the pane gets and to `sent` every message Enter sent (quoted, one a line). The files
// `dialog` (a permission dialog, no box) and `slow` (a paste is drawn 900 ms late) change it.
func claudeTUI(dir string) {
	has := func(f string) bool { _, err := os.Stat(filepath.Join(dir, f)); return err == nil }
	add := func(f, s string) {
		w, err := os.OpenFile(filepath.Join(dir, f), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
		if err == nil {
			_, _ = w.WriteString(s)
			w.Close()
		}
	}
	box := ""
	draw := func() {
		const rule = "────────────────────────────"
		out := "\x1b[?2004h\x1b[2J\x1b[H● hotovo\r\n\r\n" + rule + "\r\n"
		if has("dialog") {
			out += " Do you want to proceed?\r\n ❯ 1. Yes\r\n   2. No\r\n\r\n esc to cancel · tab to amend"
		} else {
			out += "❯\u00a0" + strings.ReplaceAll(strings.ReplaceAll(box, "\t", "    "), "\n", "\r\n  ") +
				"\x1b7\r\n" + rule + "\r\n  status\x1b8"
		}
		fmt.Print(out)
	}
	draw()
	add("ready", "x")
	const open, end = "\x1b[200~", "\x1b[201~"
	var in []byte
	buf := make([]byte, 65536)
	for {
		n, err := os.Stdin.Read(buf)
		if n <= 0 || err != nil {
			os.Exit(0)
		}
		add("raw", string(buf[:n]))
		in = append(in, buf[:n]...)
		for len(in) > 0 {
			if bytes.HasPrefix(in, []byte(open)) {
				i := bytes.Index(in, []byte(end))
				if i < 0 {
					break
				}
				box += string(in[len(open):i])
				in = in[i+len(end):]
				if has("slow") {
					time.Sleep(900 * time.Millisecond)
				}
				continue
			}
			switch in[0] {
			case '\r':
				if !has("dialog") {
					add("sent", strconv.Quote(box)+"\n")
					box = ""
				}
			case 0x1b:
				if len(in) > 1 { // a terminal program reads ESC with a byte behind it as Alt+key
					add("sent", "ALT\n")
					in = in[1:]
				}
			default:
				box += string(in[:1])
			}
			in = in[1:]
		}
		draw()
	}
}

// claude starts the TUI as the first pane of a new session; wrap is the pane's command around it. It returns the
// directory of its files. The binary is a copy under the test root: the kernel names the process after the file.
func (g *tmuxRig) claude(t *testing.T, name, wrap string) string {
	t.Helper()
	dir, err := os.MkdirTemp(g.r.Dir, "tui")
	must(t, err)
	bin := filepath.Join(g.r.Dir, "claude")
	if _, err := os.Stat(bin); err != nil {
		b, err := os.ReadFile(self(t))
		must(t, err)
		must(t, os.WriteFile(bin, b, 0o700))
	}
	cmd := fmt.Sprintf(wrap, "env ITEST_CLAUDE_TUI="+dir+" "+bin)
	cmd = "stty -icanon -echo -isig -icrnl; " + cmd
	if out, err := testenv.Tmux(t, g.sock, "new-session", "-d", "-s", name, "-x", "120", "-y", "40", cmd); err != nil {
		t.Fatal(err, out)
	}
	waitFor(t, 20*time.Second, "the TUI", func() bool { _, err := os.Stat(filepath.Join(dir, "ready")); return err == nil })
	time.Sleep(100 * time.Millisecond) // tmux reads its screen
	return dir
}

func fileText(dir, name string) string {
	b, _ := os.ReadFile(filepath.Join(dir, name))
	return string(b)
}

func inputHello(dev, link string) crp.Obj {
	return client.Hello(dev, link, 1, []string{"in.once", "rpc.exec"}, nil)
}

// in sends one input; iseq is given so that a test can repeat one.
func (c *tconn) in(sid string, iseq int64, blob string) {
	c.t.Helper()
	_ = c.nc.SetWriteDeadline(time.Now().Add(30 * time.Second)) // dial's 5 s from the start are shorter than a test on a slow runner
	c.send(crp.IN, crp.Obj{"sid": sid, "iseq": iseq, "exp": time.Now().Add(10 * time.Second).UnixMilli()}, []byte(blob))
}

func (c *tconn) inack(iseq int64, d time.Duration) string {
	c.t.Helper()
	f := c.expect(crp.INACK, d)
	if got, _ := crp.Int(f.Header, "iseq"); got != iseq {
		c.t.Fatalf("INACK %v, want iseq %d", f.Header, iseq)
	}
	st, _ := crp.Str(f.Header, "st")
	if code, ok := crp.Str(f.Header, "code"); ok {
		st += ":" + code
	}
	return st
}

func (g *tmuxRig) tmux(t *testing.T, args ...string) string {
	t.Helper()
	out, err := testenv.Tmux(t, g.sock, args...)
	if err != nil {
		t.Fatal(args, err, out)
	}
	return strings.TrimSpace(out)
}

const canary = "KANAREK-heslo"

// B6 end to end on a real tmux: the pane gets the text byte for byte as one bracketed paste and one Enter, and it is
// in no argv, no log line and no tmux buffer.
func TestInputIsDelivered(t *testing.T) {
	g := newTmuxRig(t, []string{"keep"})
	const sid = "claude-server-My Projekt ž"
	dir := g.claude(t, sid, "exec %s")
	pid := testenv.TmuxPid(t, g.sock)
	c := dial(t, g.r, inputHello("android-1", link1))
	if got := strings.Join(featsOf(c.c.First), " "); got != "in.once rpc.exec" {
		t.Fatalf("feats %q", got)
	}
	texts := []string{canary, "1", "ano", "první\n\tdruhý " + canary + "\n\ntřetí", "#(date) kill-server; kill-session -g ;", "/help", "-l", "příliš žluťoučký 👍🏽 kůň",
		strings.Repeat("řádek "+canary+"\n", 20) + "konec"}
	raw, sent := "", ""
	for i, text := range texts {
		c.in(sid, int64(i+1), text+"\r")
		if got := c.inack(int64(i+1), 10*time.Second); got != "applied" {
			t.Fatalf("%q: %s\n%s", text, got, g.d.log())
		}
		raw += "\x1b[200~" + text + "\x1b[201~\r"
		sent += strconv.Quote(text) + "\n"
	}
	if got := fileText(dir, "raw"); got != raw {
		t.Fatalf("the pane got\n%q\nwant\n%q", got, raw)
	}
	if got := fileText(dir, "sent"); got != sent {
		t.Fatalf("sent\n%s\nwant\n%s", got, sent)
	}
	c.in(sid, int64(len(texts)), "znovu\r")
	if got := c.inack(int64(len(texts)), 5*time.Second); got != "dup" {
		t.Fatal(got)
	}
	// 32768 bytes, the Enter included
	big := strings.Repeat("y", crp.MaxInBlob-1)
	n := int64(len(texts) + 1)
	for blob, want := range map[string]string{big + "y\r": "refused:E_IN_SIZE", "bez enteru": "refused:E_IN_UNSUPPORTED", "\xff\r": "refused:E_IN_UTF8"} {
		c.in(sid, n, blob)
		if got := c.inack(n, 5*time.Second); got != want {
			t.Fatal(got)
		}
		n++
	}
	if lg := g.d.log() + strings.Join(g.calls(), "\n") + g.d.stderr.String(); strings.Contains(lg, canary) {
		t.Fatalf("content in the log or an argv:\n%s", lg)
	}
	if out := g.tmux(t, "list-buffers"); out != "" {
		t.Fatalf("buffers left: %s", out)
	}
	if testenv.TmuxPid(t, g.sock) != pid {
		t.Fatal("another tmux server")
	}
}

// The first pane gets the text whatever the active one is; copy-mode is ended; a claude under a shell (the shape
// restore.sh makes) counts; a shell, a stopped session or a dialog gets nothing.
func TestInputFindsItsPane(t *testing.T) {
	g := newTmuxRig(t, []string{"shell"})
	a := g.claude(t, "claude-server-a", "exec %s")
	b := g.claude(t, "claude-server-b", "%s; exec sleep 3600")
	c := dial(t, g.r, inputHello("android-1", link1))
	var n int64
	in := func(sid, blob string) string {
		t.Helper()
		n++
		c.in(sid, n, blob)
		return c.inack(n, 10*time.Second)
	}
	g.tmux(t, "split-window", "-t", "=claude-server-a:", "sleep 3600")
	g.tmux(t, "new-window", "-t", "=claude-server-a:", "sleep 3600")
	if got := in("claude-server-a", "první panel\r"); got != "applied" || fileText(a, "sent") != "\"první panel\"\n" {
		t.Fatal(got, fileText(a, "sent"))
	}
	if cmd := g.tmux(t, "display-message", "-p", "-t", "=claude-server-b:", "#{pane_current_command}"); cmd == "claude" {
		t.Logf("pane_current_command %s", cmd)
	}
	if got := in("claude-server-b", "pod shellem\r"); got != "applied" || fileText(b, "sent") != "\"pod shellem\"\n" {
		t.Fatal(got)
	}
	g.tmux(t, "copy-mode", "-t", "=claude-server-b:")
	if got := in("claude-server-b", "po listování\r"); got != "applied" {
		t.Fatal(got)
	}
	g.tmux(t, "copy-mode", "-t", "=claude-server-b:")
	if got := in("claude-server-b", "\x1b"); got != "applied" {
		t.Fatal(got)
	}
	// applied for an Escape means tmux took the key; the pane's program writes it down a moment later
	waitFor(t, 5*time.Second, "the Escape in the pane", func() bool { return strings.HasSuffix(fileText(b, "raw"), "\r\x1b") })
	g.tmux(t, "clock-mode", "-t", "=claude-server-b:")
	if got := in("claude-server-b", "x\r"); got != "refused:E_PANE_MODE" {
		t.Fatal(got)
	}
	g.tmux(t, "copy-mode", "-q", "-t", "=claude-server-b:")
	must(t, os.WriteFile(filepath.Join(b, "dialog"), nil, 0o600))
	d := g.claude(t, "claude-server-d", "exec %s")
	must(t, os.WriteFile(filepath.Join(d, "dialog"), nil, 0o600))
	before := func() string { return fileText(d, "raw") }()
	g.tmux(t, "send-keys", "-t", "=claude-server-d:", "z") // redraws with the dialog
	waitFor(t, 5*time.Second, "the dialog", func() bool {
		return strings.Contains(g.tmux(t, "capture-pane", "-p", "-t", "=claude-server-d:"), "proceed")
	})
	for _, text := range []string{"ano\r", "1\r", "y\r", "/model\r"} {
		if got := in("claude-server-d", text); got != "refused:E_DIALOG" {
			t.Fatal(text, got)
		}
	}
	if got := fileText(d, "raw"); got != before+"z" {
		t.Fatalf("the dialog got %q", got)
	}
	if got := in("claude-server-d", "\x1b"); got != "applied" {
		t.Fatal(got)
	}
	for sid, want := range map[string]string{"shell": "refused:E_PANE_CMD", "claude-server-": "refused:E_NO_SESSION", "=shell": "refused:E_NO_SESSION"} {
		for _, blob := range []string{"rm -rf x\r", "\x1b"} {
			if got := in(sid, blob); got != want {
				t.Fatal(sid, got)
			}
		}
	}
}

// Two clients press Escape within a second: one Escape. A text sent right behind an Escape is not read as Alt+key.
func TestInputEscape(t *testing.T) {
	g := newTmuxRig(t, []string{"keep"})
	dir := g.claude(t, "claude-server-a", "exec %s")
	c1, c2 := dial(t, g.r, inputHello("android-1", link1)), dial(t, g.r, inputHello("desktop-1", link2))
	c1.in("claude-server-a", 1, "\x1b")
	c1.in("claude-server-a", 2, "hned\r")
	for i := int64(1); i <= 2; i++ {
		if got := c1.inack(i, 5*time.Second); got != "applied" {
			t.Fatal(got)
		}
	}
	if got := fileText(dir, "sent"); got != "\"hned\"\n" {
		t.Fatalf("sent %q", got)
	}
	n := len(fileText(dir, "raw"))
	for i, c := range []*tconn{c1, c2, c1} {
		iseq := int64(3 + i)
		c.in("claude-server-a", iseq, "\x1b")
		if got := c.inack(iseq, 5*time.Second); got != "applied" {
			t.Fatal(got)
		}
	}
	waitFor(t, 5*time.Second, "the Escape in the pane", func() bool { return len(fileText(dir, "raw")) > n })
	time.Sleep(200 * time.Millisecond) // a second one would be here by now
	if raw := fileText(dir, "raw")[n:]; raw != "\x1b" {
		t.Fatalf("the pane got %q", raw)
	}
}

// K13: a tmux that does not answer holds nothing but its own input.
func TestInputOnAHangingTmux(t *testing.T) {
	g := newTmuxRig(t, []string{"keep"})
	c := dial(t, g.r, inputHello("android-1", link1))
	must(t, syscall.Mkfifo(filepath.Join(g.rec, "hold"), 0o600))
	c.in("claude-server-a", 1, "ano\r")
	time.Sleep(200 * time.Millisecond)
	for i := range 20 {
		t0 := time.Now()
		c.send(crp.PING, crp.Obj{"t": int64(i)}, nil)
		c.expect(crp.PONG, 2*time.Second)
		if el := time.Since(t0); el > 100*time.Millisecond {
			t.Fatalf("PONG after %v", el)
		}
	}
	if got := c.inack(1, 8*time.Second); got != "refused:E_TMUX_SOCKET" {
		t.Fatal(got)
	}
	must(t, testenv.SafeRemoveAll(filepath.Join(g.rec, "hold")))
}

// K8: SIGTERM and crd.off in the middle of a plan: the message that arrived ends as applied, the waiting one is
// refused, and only then comes the BYE.
func TestInputEndsBeforeTheBye(t *testing.T) {
	for _, code := range []string{crp.EShutdown, crp.EOff} {
		t.Run(code, func(t *testing.T) {
			g := newTmuxRig(t, []string{"keep"})
			dir := g.claude(t, "claude-server-a", "exec %s")
			must(t, os.WriteFile(filepath.Join(dir, "slow"), nil, 0o600))
			c := dial(t, g.r, inputHello("android-1", link1))
			c.in("claude-server-a", 1, "běží\r")
			c.in("claude-server-a", 2, "čeká\r")
			waitFor(t, 5*time.Second, "the paste", func() bool { return strings.Contains(fileText(dir, "raw"), "běží") })
			if code == crp.EShutdown {
				g.d.signal(syscall.SIGTERM)
			} else {
				must(t, os.WriteFile(filepath.Join(g.r.Home, ".claude-remote", "crd.off"), nil, 0o600))
			}
			if got := c.inack(2, 5*time.Second); got != "refused:"+code {
				t.Fatal(got)
			}
			if got := c.inack(1, 5*time.Second); got != "applied" {
				t.Fatal(got)
			}
			c.expectBye(code, 5*time.Second)
			if got := fileText(dir, "sent"); got != "\"běží\"\n" {
				t.Fatalf("sent %q", got)
			}
			if out := g.tmux(t, "list-buffers"); out != "" {
				t.Fatalf("buffers left: %s", out)
			}
		})
	}
}

// R6: a client that goes away in the middle: the running input ends, the waiting one never starts.
func TestInputAfterTheClientWentAway(t *testing.T) {
	g := newTmuxRig(t, []string{"keep"})
	dir := g.claude(t, "claude-server-a", "exec %s")
	must(t, os.WriteFile(filepath.Join(dir, "slow"), nil, 0o600))
	c := dial(t, g.r, inputHello("android-1", link1))
	c.in("claude-server-a", 1, "běží\r")
	c.in("claude-server-a", 2, "čeká\r")
	waitFor(t, 5*time.Second, "the paste", func() bool { return strings.Contains(fileText(dir, "raw"), "běží") })
	c.nc.Close()
	waitFor(t, 5*time.Second, "the first message", func() bool { return fileText(dir, "sent") != "" })
	// the queue of the session is one after another: when a later message is through, the waiting one had its turn
	c2 := dial(t, g.r, inputHello("desktop-1", link2))
	c2.in("claude-server-a", 1, "další\r")
	if got := c2.inack(1, 10*time.Second); got != "applied" {
		t.Fatal(got)
	}
	if got := fileText(dir, "sent"); got != "\"běží\"\n\"další\"\n" {
		t.Fatalf("sent %q", got)
	}
}

// An IN on a connection that did not negotiate in.once is a protocol error and reaches no pane.
func TestInputWithoutTheFeature(t *testing.T) {
	g := newTmuxRig(t, []string{"keep"})
	dir := g.claude(t, "claude-server-a", "exec %s")
	c := dial(t, g.r, client.Hello("android-1", link1, 1, []string{"rpc.exec"}, nil))
	c.in("claude-server-a", 1, "ano\r")
	c.expectBye(crp.EProto, 5*time.Second)
	if raw := fileText(dir, "raw"); raw != "" {
		t.Fatalf("the pane got %q", raw)
	}
}

// B11: buffers a killed daemon left behind are gone after the start, other people's stay.
func TestInputDeletesOldBuffersAtStart(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "keep")
	for _, b := range []string{"crp-in-0123456789abcdef", "cizi"} {
		if out, err := testenv.Tmux(t, sock, "set-buffer", "-b", b, "x"); err != nil {
			t.Fatal(out)
		}
	}
	startDaemon(t, r)
	waitFor(t, 10*time.Second, "the cleanup", func() bool {
		out, _ := testenv.Tmux(t, sock, "list-buffers", "-F", "#{buffer_name}")
		return strings.TrimSpace(out) == "cizi"
	})
}
