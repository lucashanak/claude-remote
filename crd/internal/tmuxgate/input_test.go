package tmuxgate

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

const testBuf = "crp-in-0123456789abcdef"

// The typed calls take a pane id, a buffer of crd's own and one of two keys; anything else runs nothing.
func TestTypedCallsRefuseWithoutACall(t *testing.T) {
	g := &Gate{Sock: "/nonexistent/s"}
	for _, pane := range []string{"", "7", "=s:", "%", "%7;", "%7 -g", "{last}", "%7\n"} {
		_, lookErr := g.Look(pane)
		for name, err := range map[string]error{"Paste": g.Paste(testBuf, pane), "SendKey": g.SendKey(pane, KeyEnter),
			"CancelMode": g.CancelMode(pane), "Look": lookErr} {
			if err == nil {
				t.Errorf("%s into %q accepted", name, pane)
			}
		}
	}
	for _, buf := range []string{"", "mine", "crp-in-", "crp-in-1", testBuf + "0", "crp-in-0123456789ABCDEF"} {
		if g.Load(buf, []byte("x")) == nil || g.Paste(buf, "%1") == nil {
			t.Errorf("buffer %q accepted", buf)
		}
	}
	if g.DeleteBuffer("buffer0") == nil {
		t.Error("deleted somebody else's buffer")
	}
	for _, k := range []Key{0, 3, -1} {
		if g.SendKey("%1", k) == nil {
			t.Errorf("key %d accepted", k)
		}
	}
	if n := g.Calls.Load(); n != 0 {
		t.Fatalf("%d calls", n)
	}
}

// The text goes through stdin alone: it is in no argv, and not in the error of a failed call either, even when tmux
// itself prints it.
func TestTextIsInNoArgvAndNoError(t *testing.T) {
	const canary = "KANAREK-heslo"
	argv := filepath.Join(t.TempDir(), "argv") // not $HOME: that is one for the process, -count=2 would add to it
	fakeTmux(t, "tmux 3.5a", `printf '%s\n' "$*" >> "`+argv+`"; cat >&2; exit 1`)
	g := &Gate{Sock: "/nonexistent/s"}
	err := g.Load(testBuf, []byte(canary))
	if err == nil || strings.Contains(err.Error(), canary) {
		t.Fatalf("error %v", err)
	}
	for _, err := range []error{g.Paste(testBuf, "%1"), g.SendKey("%1", KeyEnter)} {
		if err == nil || strings.Contains(err.Error(), "%1") || strings.Contains(err.Error(), testBuf) {
			t.Fatalf("error %v", err)
		}
	}
	b, _ := os.ReadFile(argv)
	want := "-N -S /nonexistent/s load-buffer -b " + testBuf + " -\n" +
		"-N -S /nonexistent/s paste-buffer -p -r -d -b " + testBuf + " -t %1\n" +
		"-N -S /nonexistent/s send-keys -t %1 Enter\n"
	if string(b) != want {
		t.Fatalf("argv:\n%s", b)
	}
}

// On a real tmux: the first pane of exactly that session, whatever window or pane is the active one, also with a
// space in the name; an unknown session is an answer, not an error.
func TestFirstPaneAndLook(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "claude-server-a", "claude-server-a b", "claude-server-ž")
	first := map[string]string{}
	for _, s := range []string{"claude-server-a", "claude-server-a b", "claude-server-ž"} {
		out, err := testenv.Tmux(t, sock, "display-message", "-p", "-t", "="+s+":", "#{pane_id}")
		if err != nil {
			t.Fatal(out)
		}
		first[s] = strings.TrimSpace(out)
		for _, a := range [][]string{{"split-window", "-t", "=" + s + ":", "sleep 3600"}, {"new-window", "-t", "=" + s + ":", "sleep 3600"}} {
			if out, err := testenv.Tmux(t, sock, a...); err != nil {
				t.Fatal(out)
			}
		}
	}
	g := &Gate{Sock: sock}
	for s, want := range first {
		p, ok, err := g.FirstPane(s)
		if err != nil || !ok || p.ID != want || p.Pid <= 0 {
			t.Fatalf("%s: %+v %v %v, want %s", s, p, ok, err, want)
		}
	}
	for _, s := range []string{"claude-server", "claude-server-a ", "claude-server-", "=claude-server-a", "%0", ""} {
		if p, ok, err := g.FirstPane(s); ok || err != nil {
			t.Fatalf("%q: %+v %v %v", s, p, ok, err)
		}
	}
	pane := first["claude-server-a"]
	if s, err := g.Look(pane); err != nil || s.Modes != 0 || s.Blocked {
		t.Fatalf("%+v %v", s, err)
	}
	if out, err := testenv.Tmux(t, sock, "copy-mode", "-t", pane); err != nil {
		t.Fatal(out)
	}
	if s, err := g.Look(pane); err != nil || s.Modes != 1 || s.Mode != "copy-mode" {
		t.Fatalf("%+v %v", s, err)
	}
	if err := g.CancelMode(pane); err != nil {
		t.Fatal(err)
	}
	if out, err := testenv.Tmux(t, sock, "select-pane", "-d", "-t", pane); err != nil {
		t.Fatal(out)
	}
	if s, err := g.Look(pane); err != nil || s.Modes != 0 || !s.Blocked {
		t.Fatalf("%+v %v", s, err)
	}
	if _, err := g.Look("%99999"); err == nil {
		t.Fatal("a pane that is not there")
	}
}

func TestBuffersAreOnlyOurs(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "a")
	g := &Gate{Sock: sock}
	if b, err := g.Buffers(); err != nil || len(b) != 0 {
		t.Fatal(b, err)
	}
	if out, err := testenv.Tmux(t, sock, "set-buffer", "-b", "cizi", "x"); err != nil {
		t.Fatal(out)
	}
	if err := g.Load(testBuf, []byte("ž; kill-server #(id) -g\n")); err != nil {
		t.Fatal(err)
	}
	if b, err := g.Buffers(); err != nil || len(b) != 1 || b[0] != testBuf {
		t.Fatal(b, err)
	}
	if out, _ := testenv.Tmux(t, sock, "show-buffer", "-b", testBuf); !strings.HasPrefix(out, "ž; kill-server #(id) -g\n") {
		t.Fatalf("%q", out)
	}
	if err := g.DeleteBuffer(testBuf); err != nil {
		t.Fatal(err)
	}
	if b, _ := g.Buffers(); len(b) != 0 {
		t.Fatal(b)
	}
}
